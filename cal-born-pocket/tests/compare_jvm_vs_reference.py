#!/usr/bin/env python3
"""
Teste 3 — correspondência entre a execução do projeto .catrobat no INTERPRETADOR
OFICIAL do Catroid (JVM, tests/catroid_jvm/CalBornRunTest.java) e a referência
numérica Python (deploy_reference.py).

Compara, para cada prompt:
  * tokenização feita pelos BLOCOS (variável TB) x tokenizer Python;
  * tokens gerados pelos BLOCOS (variável IDS, decodificação gulosa, temp=0)
    x tokens gerados pela referência Python;
  * texto final (variável RESP).
Uso: compare_jvm_vs_reference.py <jvm_results.json> [maxr] [saida.json]
"""
import json
import os
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, ROOT)
sys.path.insert(0, os.path.join(ROOT, "model"))
from tokenizer import Tokenizer, U_ID, C_ID, E_ID  # noqa: E402
from deploy_reference import DeployModel  # noqa: E402


def codes(sv):
    sv = sv.lstrip("#")
    return [int(sv[i:i + 4]) - 1000 for i in range(0, len(sv), 4)]


def ref_generate(dm, ids_prompt, maxr):
    """Replica o laço do bloco 'gerar' (contexto limpo antes de cada prompt)."""
    dm.reset()
    feed = [U_ID] + ids_prompt + [C_ID]
    for t in feed[:-1]:
        dm.step(t, full=False)
    tid, out = C_ID, []
    while True:
        hc = dm.step(tid)
        top = dm.topk_from_codes(hc)
        tid = dm.sample(top, 0.0, 8, 0.0)
        if tid != E_ID:
            out.append(tid)
        if tid == E_ID or len(out) >= maxr or dm.T >= dm.ctx:
            break
    return out, top


def main():
    res_path = sys.argv[1]
    maxr = int(sys.argv[2]) if len(sys.argv) > 2 else 24
    out_path = sys.argv[3] if len(sys.argv) > 3 else os.path.join(ROOT, "tests", "results", "jvm_vs_reference.json")
    jr = json.load(open(res_path, encoding="utf-8"))
    tok = Tokenizer.load(os.path.join(ROOT, "model", "final", "tokenizer.json"))
    dm = DeployModel(os.path.join(ROOT, "model", "export", "weights_catrobat.json"))
    report = {"runs": []}
    ok_tok = ok_gen = 0
    for r in jr["runs"]:
        py_tok = tok.encode_text(r["prompt"])
        cat_tok = codes(r["TB"])
        ref_ids, _ = ref_generate(dm, py_tok, maxr)
        xdiff = None
        if "x_final" in r:
            import numpy as np
            xdiff = float(np.abs(np.array(r["x_final"], dtype=float) - dm.last_x).max())
        cat_ids = codes(r["IDS"])
        same_tok = py_tok == cat_tok
        same_gen = ref_ids == cat_ids
        ok_tok += same_tok
        ok_gen += same_gen
        report["runs"].append({
            "prompt": r["prompt"],
            "tokenizacao_identica": same_tok,
            "tokens_python": py_tok, "tokens_catrobat": cat_tok,
            "geracao_identica": same_gen,
            "texto_referencia": tok.decode(ref_ids), "texto_catrobat": r["RESP"],
            "ids_referencia": ref_ids, "ids_catrobat": cat_ids,
            "act_calls": r["act_calls"],
            "max_abs_diff_residual_final_x": xdiff,
        })
        print(f"{'OK ' if same_tok and same_gen else 'DIF'} {r['prompt']!r}\n    catrobat : {r['RESP']!r}\n"
              f"    referência: {tok.decode(ref_ids)!r}  (tokenização igual={same_tok}, geração igual={same_gen}, "
              f"max|dx|={xdiff})")
    report["tokenizacao_identica"] = f"{ok_tok}/{len(jr['runs'])}"
    report["geracao_identica"] = f"{ok_gen}/{len(jr['runs'])}"
    os.makedirs(os.path.dirname(out_path), exist_ok=True)
    json.dump(report, open(out_path, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    print(json.dumps({k: v for k, v in report.items() if k != "runs"}))


if __name__ == "__main__":
    main()
