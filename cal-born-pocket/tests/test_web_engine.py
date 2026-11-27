#!/usr/bin/env python3
"""
Teste 5 — motor JavaScript da versão web (web/cal_engine.js, executado no Node)
x referência Python (deploy_reference.py), que por sua vez coincide token a token
com o projeto .catrobat no interpretador oficial do Catroid.

Compara: tokenização, geração gulosa (prompts de treino, inéditos e livres) e os
códigos de saída da projeção final em teacher forcing nas amostras de validação.
Gera tests/results/web_engine.json
"""
import json
import os
import subprocess
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, ROOT)
sys.path.insert(0, os.path.join(ROOT, "model"))
from tokenizer import Tokenizer, U_ID, C_ID, E_ID  # noqa: E402
from deploy_reference import DeployModel  # noqa: E402
from train import load_samples  # noqa: E402

NODE = r"""
const fs = require('fs');
const Eng = require(process.argv[2]);
const W = JSON.parse(fs.readFileSync(process.argv[3], 'utf8'));
const job = JSON.parse(fs.readFileSync(process.argv[4], 'utf8'));
const e = new Eng(W);
const out = {gen: [], tf: []};
const t0 = Date.now(); let steps = 0;
for (const p of job.prompts) {
  e.reset();
  const ids = [0, ...e.encode(p), 1];
  for (const t of ids.slice(0, -1)) e.step(t, false);
  let tid = 1; const res = [];
  while (true) {
    const hc = e.step(tid, true); steps++;
    tid = e.sample(e.topk(hc, 8), 0, 0).id;
    if (tid !== 2) res.push(tid);
    if (tid === 2 || res.length >= job.maxr || e.T() >= e.ctx) break;
  }
  out.gen.push({tokens: e.encode(p), ids: res, text: e.decode(res)});
}
const genMs = Date.now() - t0;
for (const s of job.tf) {
  e.reset(); const codes = [];
  for (const t of s) codes.push(Array.from(e.step(t, true)));
  out.tf.push(codes);
}
out.ms_per_generated_token = genMs / steps;
console.log(JSON.stringify(out));
"""


def main():
    tok = Tokenizer.load(os.path.join(ROOT, "model", "final", "tokenizer.json"))
    wpath = os.path.join(ROOT, "model", "export", "weights_catrobat.json")
    dm = DeployModel(wpath)
    held = [l.split("\t")[0] for l in open(os.path.join(ROOT, "data", "heldout_prompts.txt"), encoding="utf-8")]
    prompts = ["oi, tudo bem?", "Qual é o seu nome?", "qual é a capital da frança?", "que som faz o gato?",
               "Olá CAL, quem é você?", "você precisa de internet?", "ÁGUA e PÃO, 123!"] + held
    maxr = 40
    tf = [s[:64] for s in load_samples(os.path.join(ROOT, "data", "dataset_val.txt"), tok, 64)[:40]]
    work = os.path.join(ROOT, "tests", "results")
    os.makedirs(work, exist_ok=True)
    jp = os.path.join(work, "_web_job.json")
    json.dump({"prompts": prompts, "maxr": maxr, "tf": tf}, open(jp, "w", encoding="utf-8"), ensure_ascii=False)
    sp = os.path.join(work, "_web_node.js")
    open(sp, "w").write(NODE)
    r = subprocess.run(["node", sp, os.path.join(ROOT, "web", "cal_engine.js"), wpath, jp],
                       capture_output=True, text=True, check=True)
    js = json.loads(r.stdout)
    os.remove(jp)
    os.remove(sp)
    same_tok = same_gen = 0
    rows = []
    for p, g in zip(prompts, js["gen"]):
        py_tok = tok.encode_text(p)
        dm.reset()
        feed = [U_ID] + py_tok + [C_ID]
        for t in feed[:-1]:
            dm.step(t, full=False)
        tid, ref = C_ID, []
        while True:
            tid = dm.sample(dm.topk_from_codes(dm.step(tid)), 0.0, 8, 0.0)
            if tid != E_ID:
                ref.append(tid)
            if tid == E_ID or len(ref) >= maxr or dm.T >= dm.ctx:
                break
        st, sg = py_tok == g["tokens"], ref == g["ids"]
        same_tok += st
        same_gen += sg
        rows.append({"prompt": p, "js": g["text"], "python": tok.decode(ref), "tokens_iguais": st, "geracao_igual": sg})
    max_code_diff = 0
    for s, codes in zip(tf, js["tf"]):
        dm.reset()
        for t, cj in zip(s, codes):
            hc = dm.step(t)
            max_code_diff = max(max_code_diff, max(abs(a - b) for a, b in zip(hc, cj)))
    res = {"prompts": len(prompts), "tokenizacao_identica": f"{same_tok}/{len(prompts)}",
           "geracao_identica": f"{same_gen}/{len(prompts)}",
           "teacher_forcing_max_diff_codigos": max_code_diff,
           "posicoes_teacher_forcing": sum(len(s) for s in tf),
           "node_ms_por_token_gerado": round(js["ms_per_generated_token"], 3), "linhas": rows}
    json.dump(res, open(os.path.join(work, "web_engine.json"), "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    print(json.dumps({k: v for k, v in res.items() if k != "linhas"}, ensure_ascii=False, indent=1))
    for row in rows:
        if not (row["tokens_iguais"] and row["geracao_igual"]):
            print("DIF", row)
    ok = same_tok == len(prompts) and same_gen == len(prompts) and max_code_diff <= 1
    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    main()
