#!/usr/bin/env python3
"""
CAL 0.5 -> GGUF para o CAL Mobile.

Pipeline (cada etapa valida a anterior e grava tudo em <out>/export_report.json):
  1. carrega Qwen3-1.7B-Base (pasta local ou id do Hugging Face);
  2. carrega o adaptador LoRA escolhido (best_adapter/ ou final_adapter/ do treino QLoRA);
  3. valida compatibilidade (tipo PEFT, base declarada, módulos-alvo, rank, formas dos tensores);
  4. funde os pesos com PEFT (merge_and_unload) e mede quanto cada módulo mudou;
  5. salva o modelo fundido (safetensors) + tokenizer + chat template;
  6. converte para GGUF (convert_hf_to_gguf.py do llama.cpp, mesmo commit do app);
  7. quantiza para Q4_K_M (llama-quantize);
  8. confere metadados e tokenizer do GGUF (gguf-py);
  9. executa um teste real de inferência (llama-completion/llama-simple) com o template do Qwen3
     sem "thinking" — o mesmo formato usado no treino (enable_thinking=False);
 10. grava SHA-256 e instruções de importação no Android.

Um adaptador LoRA NÃO é um modelo completo: sem a base exata (Qwen/Qwen3-1.7B-Base) ele não roda.

Uso:
  python3 export_cal05.py --adapter /caminho/best_adapter --base Qwen/Qwen3-1.7B-Base \
      --llama-cpp /caminho/llama.cpp --llama-bin /caminho/llama.cpp/build/bin --out ./cal05_export
"""
import argparse
import hashlib
import json
import os
import shutil
import subprocess
import sys
import time

EXPECTED_BASE = "Qwen/Qwen3-1.7B-Base"
EXPECTED_TARGETS = {"q_proj", "k_proj", "v_proj", "o_proj", "gate_proj", "up_proj", "down_proj"}
FILE_TYPE_Q4_K_M = 15


def sha256(path, bufsize=1 << 22):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        while True:
            b = f.read(bufsize)
            if not b:
                break
            h.update(b)
    return h.hexdigest()


def log(rep, key, value):
    rep[key] = value
    print(f"[{key}] {json.dumps(value, ensure_ascii=False)[:400]}", flush=True)


def validate_adapter(adapter_dir, rep):
    cfg_path = os.path.join(adapter_dir, "adapter_config.json")
    if not os.path.isfile(cfg_path):
        raise SystemExit(f"ERRO: {cfg_path} não existe. Isto não é um adaptador PEFT "
                         "(use best_adapter/ ou final_adapter/, não a pasta checkpoints/).")
    weights = [f for f in ("adapter_model.safetensors", "adapter_model.bin") if os.path.isfile(os.path.join(adapter_dir, f))]
    if not weights:
        raise SystemExit("ERRO: adaptador sem adapter_model.safetensors/.bin")
    cfg = json.load(open(cfg_path))
    problems = []
    if cfg.get("peft_type") != "LORA":
        problems.append(f"peft_type={cfg.get('peft_type')} (esperado LORA)")
    base = cfg.get("base_model_name_or_path", "")
    if base and base.rstrip("/").split("/")[-1] != EXPECTED_BASE.split("/")[-1]:
        problems.append(f"adaptador treinado sobre '{base}', não sobre {EXPECTED_BASE}")
    targets = set(cfg.get("target_modules") or [])
    if targets and not targets <= EXPECTED_TARGETS:
        problems.append(f"módulos-alvo inesperados: {sorted(targets - EXPECTED_TARGETS)}")
    meta = None
    mp = os.path.join(adapter_dir, "cal05_meta.json")
    if os.path.isfile(mp):
        meta = json.load(open(mp))
        if meta.get("completed") is False:
            problems.append("cal05_meta.json indica treino PARCIAL (completed=false)")
    log(rep, "adapter", {"dir": adapter_dir, "weights": weights[0], "r": cfg.get("r"), "lora_alpha": cfg.get("lora_alpha"),
                         "target_modules": sorted(targets), "base_declared": base, "cal05_meta": meta,
                         "sha256": sha256(os.path.join(adapter_dir, weights[0]))})
    if problems:
        log(rep, "adapter_warnings", problems)
    return cfg


def merge(base, adapter_dir, merged_dir, rep, dtype_name):
    import torch
    from peft import PeftModel
    from transformers import AutoModelForCausalLM, AutoTokenizer
    dtype = {"bf16": torch.bfloat16, "fp16": torch.float16, "fp32": torch.float32}[dtype_name]
    t0 = time.time()
    model = AutoModelForCausalLM.from_pretrained(base, torch_dtype=dtype, low_cpu_mem_usage=True)
    n_params = sum(p.numel() for p in model.parameters())
    if n_params < 1.0e9 or n_params > 2.5e9:
        raise SystemExit(f"ERRO: base com {n_params} parâmetros; esperado ~1,7B ({EXPECTED_BASE})")
    before = {n: p.detach().float().clone() for n, p in model.named_parameters() if n.endswith(("q_proj.weight", "down_proj.weight")) and ".layers.0." in n}
    peft_model = PeftModel.from_pretrained(model, adapter_dir)  # falha se formas forem incompatíveis
    n_lora = sum(p.numel() for n, p in peft_model.named_parameters() if "lora_" in n)
    merged = peft_model.merge_and_unload()
    delta = {}
    for n, p in merged.named_parameters():
        if n in before:
            delta[n] = float((p.detach().float() - before[n]).abs().max())
    log(rep, "merge", {"base": base, "base_params": n_params, "lora_params": n_lora, "dtype": dtype_name,
                       "max_abs_delta_layer0": delta, "seconds": round(time.time() - t0, 1)})
    if all(v == 0.0 for v in delta.values()):
        log(rep, "merge_warning", "o adaptador não alterou os pesos verificados (B=0?)")
    os.makedirs(merged_dir, exist_ok=True)
    merged.save_pretrained(merged_dir, safe_serialization=True, max_shard_size="5GB")
    tok_src = adapter_dir if os.path.isfile(os.path.join(adapter_dir, "tokenizer_config.json")) else base
    tok = AutoTokenizer.from_pretrained(tok_src)
    tok.save_pretrained(merged_dir)
    # prompt de referência no formato do treino (Qwen3, enable_thinking=False)
    msgs = [{"role": "user", "content": "Explique em uma frase o que é um algoritmo."}]
    try:
        ref = tok.apply_chat_template(msgs, tokenize=False, add_generation_prompt=True, enable_thinking=False)
    except TypeError:
        ref = tok.apply_chat_template(msgs, tokenize=False, add_generation_prompt=True)
    log(rep, "merged", {"dir": merged_dir, "tokenizer_from": tok_src, "chat_template_present": bool(tok.chat_template),
                        "reference_prompt": ref, "eos_token": tok.eos_token, "pad_token": tok.pad_token})
    return ref


def convert(llama_cpp, merged_dir, out_dir, outtype, rep):
    script = os.path.join(llama_cpp, "convert_hf_to_gguf.py")
    if not os.path.isfile(script):
        raise SystemExit(f"ERRO: {script} não encontrado")
    out = os.path.join(out_dir, f"cal05-{outtype}.gguf")
    env = dict(os.environ, PYTHONPATH=os.path.join(llama_cpp, "gguf-py") + os.pathsep + os.environ.get("PYTHONPATH", ""))
    t0 = time.time()
    subprocess.run([sys.executable, script, merged_dir, "--outfile", out, "--outtype", outtype], check=True, env=env)
    log(rep, "convert", {"out": out, "outtype": outtype, "bytes": os.path.getsize(out), "seconds": round(time.time() - t0, 1)})
    return out


def quantize(llama_bin, src, out_dir, qtype, rep, prefix="CAL-0.5"):
    exe = shutil.which("llama-quantize", path=llama_bin) or os.path.join(llama_bin, "llama-quantize")
    out = os.path.join(out_dir, f"{prefix}-{qtype}.gguf")
    t0 = time.time()
    subprocess.run([exe, src, out, qtype], check=True)
    log(rep, "quantize", {"out": out, "type": qtype, "bytes": os.path.getsize(out), "seconds": round(time.time() - t0, 1)})
    return out


def verify(llama_cpp, gguf_path, qtype, rep):
    sys.path.insert(0, os.path.join(llama_cpp, "gguf-py"))
    from gguf import GGUFReader
    r = GGUFReader(gguf_path)

    def field(name):
        f = r.fields.get(name)
        if f is None:
            return None
        if f.types and f.types[0].name == "STRING" and len(f.types) == 1:
            return bytes(f.parts[f.data[0]]).decode("utf-8", "replace")
        if f.types and f.types[0].name == "ARRAY":
            return len(f.data)
        return f.parts[f.data[0]].tolist()[0] if f.data else None

    info = {
        "architecture": field("general.architecture"),
        "file_type": field("general.file_type"),
        "context_length": field("qwen3.context_length"),
        "block_count": field("qwen3.block_count"),
        "tokenizer_model": field("tokenizer.ggml.model"),
        "n_vocab": field("tokenizer.ggml.tokens"),
        "eos_token_id": field("tokenizer.ggml.eos_token_id"),
        "chat_template_chars": len(field("tokenizer.chat_template") or ""),
        "tensors": len(r.tensors),
    }
    problems = []
    if info["architecture"] != "qwen3":
        problems.append(f"arquitetura {info['architecture']} (esperado qwen3)")
    if qtype == "Q4_K_M" and info["file_type"] != FILE_TYPE_Q4_K_M:
        problems.append(f"file_type {info['file_type']} (esperado {FILE_TYPE_Q4_K_M} = Q4_K_M)")
    if not info["chat_template_chars"]:
        problems.append("GGUF sem tokenizer.chat_template")
    if info["tokenizer_model"] != "gpt2":
        problems.append(f"tokenizer {info['tokenizer_model']} (Qwen usa BPE 'gpt2')")
    info["problems"] = problems
    log(rep, "verify", info)
    if problems:
        raise SystemExit("ERRO na verificação do GGUF: " + "; ".join(problems))


def inference_test(llama_bin, gguf_path, prompt, rep, n_predict=64):
    exe = None
    for name in ("llama-completion", "llama-simple", "llama-cli"):
        cand = os.path.join(llama_bin, name)
        if os.path.isfile(cand):
            exe = cand
            break
    if exe is None:
        log(rep, "inference_test", "pulado: llama-completion/llama-simple/llama-cli não encontrados")
        return
    if exe.endswith("llama-simple"):
        cmd = [exe, "-m", gguf_path, "-n", str(n_predict), prompt]
    else:
        cmd = [exe, "-m", gguf_path, "-p", prompt, "-n", str(n_predict), "--temp", "0", "-no-cnv", "-c", "2048"]
    t0 = time.time()
    p = subprocess.run(cmd, capture_output=True, text=True, timeout=1800)
    out = p.stdout
    log(rep, "inference_test", {"exe": os.path.basename(exe), "returncode": p.returncode,
                                "seconds": round(time.time() - t0, 1), "output": out[-1200:],
                                "stderr_tail": p.stderr[-800:]})
    if p.returncode != 0:
        raise SystemExit("ERRO: o teste de inferência falhou")


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--adapter", required=True, help="best_adapter/ ou final_adapter/")
    ap.add_argument("--base", default=EXPECTED_BASE, help="id HF ou pasta local do Qwen3-1.7B-Base")
    ap.add_argument("--llama-cpp", required=True, help="checkout do llama.cpp (mesmo commit do app)")
    ap.add_argument("--llama-bin", required=True, help="pasta com llama-quantize e llama-completion/llama-simple")
    ap.add_argument("--out", default="cal05_export")
    ap.add_argument("--quant", default="Q4_K_M")
    ap.add_argument("--merge-dtype", default="bf16", choices=["bf16", "fp16", "fp32"])
    ap.add_argument("--outtype", default="bf16", choices=["bf16", "f16", "f32"])
    ap.add_argument("--keep-intermediate", action="store_true")
    args = ap.parse_args()
    os.makedirs(args.out, exist_ok=True)
    rep = {"tool": "export_cal05.py", "started": time.strftime("%Y-%m-%d %H:%M:%S")}
    try:
        validate_adapter(args.adapter, rep)
        # adaptador de teste (make_test_adapter.py) nunca gera um arquivo chamado "CAL-0.5"
        is_test = bool((rep["adapter"].get("cal05_meta") or {}).get("test_adapter"))
        prefix = "TESTE-nao-e-CAL05" if is_test else "CAL-0.5"
        if is_test:
            log(rep, "test_adapter_warning", "adaptador ALEATÓRIO de teste: o GGUF serve só para validar o pipeline, não é o CAL 0.5")
        merged_dir = os.path.join(args.out, "merged_hf")
        prompt = merge(args.base, args.adapter, merged_dir, rep, args.merge_dtype)
        hi = convert(args.llama_cpp, merged_dir, args.out, args.outtype, rep)
        q = quantize(args.llama_bin, hi, args.out, args.quant, rep, prefix)
        verify(args.llama_cpp, q, args.quant, rep)
        inference_test(args.llama_bin, q, prompt, rep)
        log(rep, "final", {"gguf": q, "bytes": os.path.getsize(q), "sha256": sha256(q),
                           "android": "Copie o arquivo para o celular e importe em CAL Mobile > Modelos > "
                                      "Importar GGUF; depois toque em 'Usar como CAL 0.5'."})
        if not args.keep_intermediate:
            os.remove(hi)
            shutil.rmtree(merged_dir, ignore_errors=True)
    finally:
        rep["finished"] = time.strftime("%Y-%m-%d %H:%M:%S")
        json.dump(rep, open(os.path.join(args.out, "export_report.json"), "w"), ensure_ascii=False, indent=1)


if __name__ == "__main__":
    main()
