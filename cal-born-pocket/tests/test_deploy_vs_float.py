#!/usr/bin/env python3
"""
Teste 1 — correspondência entre o modelo PyTorch (float) e o modelo IMPLANTADO
(pesos quantizados lidos dos textos que vão no .catrobat, aritmética idêntica à
dos blocos). Mede:
  * perda de validação (teacher forcing) dos dois;
  * concordância do token mais provável (argmax) posição a posição;
  * geração gulosa em prompts do treino e prompts INÉDITOS (heldout_prompts.txt).
Gera tests/results/deploy_vs_float.json
"""
import json
import math
import os
import sys

import numpy as np
import torch
import torch.nn.functional as F

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, ROOT)
sys.path.insert(0, os.path.join(ROOT, "model"))
from tokenizer import Tokenizer, U_ID, C_ID, E_ID  # noqa: E402
from train import CalBorn, QLinear, load_samples  # noqa: E402
from deploy_reference import DeployModel  # noqa: E402


def gen_deploy(dm, tok, prompt, max_new=40):
    dm.reset()
    ids = [U_ID] + tok.encode_text(prompt) + [C_ID]
    for t in ids[:-1]:
        dm.step(t, full=False)
    cur, out = ids[-1], []
    for _ in range(max_new):
        if dm.T >= dm.ctx:
            break
        hc = dm.step(cur)
        top = dm.topk_from_codes(hc)
        nxt = dm.sample(top, 0.0, 8, 0.0)
        if nxt == E_ID:
            break
        out.append(nxt)
        cur = nxt
    return tok.decode(out), out


@torch.no_grad()
def gen_float(model, tok, prompt, max_new=40):
    QLinear.qat = True   # o modelo implantado é o quantizado (QAT)
    ids = [U_ID] + tok.encode_text(prompt) + [C_ID]
    out = []
    for _ in range(max_new):
        if len(ids) >= model.cfg["ctx"]:
            break
        logits = model(torch.tensor([ids]))[0, -1].clone()
        logits[U_ID] = -1e9
        logits[C_ID] = -1e9
        nxt = int(torch.argmax(logits))
        if nxt == E_ID:
            break
        ids.append(nxt)
        out.append(nxt)
    QLinear.qat = False
    return tok.decode(out), out


def main():
    run = os.path.join(ROOT, "model", "final")
    ck = torch.load(os.path.join(run, "checkpoint.pt"), map_location="cpu")
    model = CalBorn(ck["config"])
    model.load_state_dict(ck["state_dict"])
    model.eval()
    tok = Tokenizer.load(os.path.join(run, "tokenizer.json"))
    dm = DeployModel(os.path.join(ROOT, "model", "export", "weights_catrobat.json"))
    ctx = ck["config"]["ctx"]

    val = load_samples(os.path.join(ROOT, "data", "dataset_val.txt"), tok, ctx)
    tot_f = tot_d = tot_q = 0.0
    n = agree = agree_q = 0
    max_logit_diff = max_q_diff = 0.0
    for s in val:
        s = s[:ctx + 1]
        x, y = s[:-1], s[1:]
        with torch.no_grad():
            QLinear.qat = False
            lf = model(torch.tensor([x]))[0].double().numpy()
            QLinear.qat = True
            lq = model(torch.tensor([x]))[0].double().numpy()
            QLinear.qat = False
        dm.reset()
        for t, (xi, yi) in enumerate(zip(x, y)):
            ld = dm.step(xi, all_logits=True)
            pf = lf[t] - lf[t].max()
            pd = ld - ld.max()
            tot_f += -(pf[yi] - math.log(np.exp(pf).sum()))
            tot_d += -(pd[yi] - math.log(np.exp(pd).sum()))
            pq = lq[t] - lq[t].max()
            tot_q += -(pq[yi] - math.log(np.exp(pq).sum()))
            agree += int(np.argmax(lf[t]) == np.argmax(ld))
            agree_q += int(np.argmax(lq[t]) == np.argmax(ld))
            max_logit_diff = max(max_logit_diff, float(np.abs(lf[t] - ld).max()))
            max_q_diff = max(max_q_diff, float(np.abs(lq[t] - ld).max()))
            n += 1
    res = {"val_tokens": n, "val_loss_float_shadow_weights": tot_f / n,
           "val_loss_torch_fakequant": tot_q / n, "val_loss_deployed": tot_d / n,
           "argmax_agreement_vs_fakequant": agree_q / n, "max_abs_logit_diff_vs_fakequant": max_q_diff,
           "argmax_agreement_vs_float_shadow": agree / n, "max_abs_logit_diff_vs_float_shadow": max_logit_diff,
           "generations": []}

    prompts = ["oi, tudo bem?", "qual é o seu nome?", "qual é a capital da frança?",
               "que som faz o gato?", "quanto é 2 mais 3?", "o que é um planeta?"]
    held = [l.rstrip("\n").split("\t") for l in open(os.path.join(ROOT, "data", "heldout_prompts.txt"), encoding="utf-8")]
    novel = ["Olá CAL, quem é você?", "qual é a cor da neve?", "me diga a capital da espanha",
             "o leão vive onde?", "você gosta de música?", "o que faz um bombeiro?"]
    same = 0
    total = 0
    for kind, plist in (("treino", [(p, None) for p in prompts]), ("inedito_heldout", held),
                        ("inedito_livre", [(p, None) for p in novel])):
        for p, ref in plist:
            tf, idf = gen_float(model, tok, p)
            td, idd = gen_deploy(dm, tok, p)
            total += 1
            same += int(idf == idd)
            res["generations"].append({"tipo": kind, "prompt": p, "esperado": ref,
                                       "float": tf, "implantado": td, "identicos": idf == idd})
    res["greedy_identical_fraction"] = same / total
    os.makedirs(os.path.join(ROOT, "tests", "results"), exist_ok=True)
    with open(os.path.join(ROOT, "tests", "results", "deploy_vs_float.json"), "w", encoding="utf-8") as f:
        json.dump(res, f, ensure_ascii=False, indent=1)
    print(json.dumps({k: v for k, v in res.items() if k != "generations"}, indent=1))
    for g in res["generations"]:
        print(f"[{g['tipo']}] {g['prompt']!r}\n   float: {g['float']!r}\n   impl.: {g['implantado']!r}"
              + (f"\n   esperado: {g['esperado']!r}" if g['esperado'] else ""))


if __name__ == "__main__":
    main()
