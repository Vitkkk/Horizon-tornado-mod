#!/usr/bin/env python3
"""
Teste 4 — núcleos matemáticos usados pelos blocos (em Python, emulando a semântica
do Catroid quando relevante). Complementa o teste no interpretador oficial.

  a) produto escalar por ln(prod power(e_k, c_k)) com multiplicação BigDecimal
     (DECIMAL128 + BigDecimal.valueOf(double), como em FormulaElement) vs np.dot;
  b) softmax estável (subtrai o máximo) vs softmax direta, e caso de overflow;
  c) GELU escrito como h/(1+exp(-2u)) vs GELU-tanh do PyTorch;
  d) top-k por inserção atômica em texto (mesmas fórmulas de subtext/join3) vs ordenação;
  e) formato dos códigos de 7 dígitos (ida e volta) e cabeçalhos das linhas;
  f) tokenizer: normalização e codificação gulosa (ida e volta).
"""
import json
import math
import os
import random
import sys
from decimal import Decimal, getcontext

import numpy as np
import torch
import torch.nn.functional as F

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, ROOT)
sys.path.insert(0, os.path.join(ROOT, "model"))
from deploy_reference import DeployModel, gelu_cal, dec  # noqa: E402
from tokenizer import Tokenizer, normalize  # noqa: E402

getcontext().prec = 34   # MathContext.DECIMAL128


def bd_mult(a, b):
    """MULT do Catroid: BigDecimal.valueOf(a).multiply(BigDecimal.valueOf(b), DECIMAL128).doubleValue()"""
    return float(Decimal(repr(float(a))) * Decimal(repr(float(b))))


def balanced_product(xs):
    xs = list(xs)
    while len(xs) > 1:
        nxt = [bd_mult(xs[i], xs[i + 1]) for i in range(0, len(xs) - 1, 2)]
        if len(xs) % 2:
            nxt.append(xs[-1])
        xs = nxt
    return xs[0]


def main():
    out = {}
    rng = np.random.default_rng(0)
    dm = DeployModel(os.path.join(ROOT, "model", "export", "weights_catrobat.json"))
    alpha = dm.alpha["ln"]
    # a) produto escalar
    errs = []
    M = dm.M["Mqkv0"]
    for trial in range(200):
        z = rng.normal(size=32)
        z = (z - z.mean()) / z.std()
        e = np.exp(alpha * z)
        r = trial % M.rows
        prod = balanced_product([math.pow(e[k], M.c[r, k]) for k in range(32)])
        via_blocks = math.log(prod) / alpha
        direct = float(M.c[r] @ z)
        errs.append(abs(via_blocks - direct) / max(1.0, abs(direct)))
    out["dot_product_power_trick_max_rel_err"] = max(errs)
    # b) softmax estável
    s = rng.normal(size=64) * 5
    w = np.exp(s - s.max())
    p_stable = w / w.sum()
    p_direct = np.exp(s) / np.exp(s).sum()
    big = s + 800.0
    with np.errstate(over="ignore", invalid="ignore"):
        naive_big = np.exp(big) / np.exp(big).sum()
    wb = np.exp(big - big.max())
    out["softmax_stable_vs_direct_max_err"] = float(np.abs(p_stable - p_direct).max())
    out["softmax_naive_overflows_on_large_scores"] = bool(np.isnan(naive_big).any())
    out["softmax_stable_ok_on_large_scores"] = bool(np.isfinite(wb / wb.sum()).all())
    # c) GELU
    h = np.linspace(-12, 12, 4001)
    g_t = F.gelu(torch.tensor(h), approximate="tanh").numpy()
    out["gelu_formula_max_err"] = float(np.abs(gelu_cal(h) - g_t).max())
    # d) top-k por inserção em texto (mesmas operações das fórmulas, índices 1-based)
    def subtext(a, b, t):
        a, b = int(a) - 1, int(b)
        return t[a:b] if 0 <= a <= b <= len(t) else ""
    ok = True
    for trial in range(300):
        TK = "#" + "10000001000" * 8
        vals = [int(v) for v in rng.integers(1_000_000, 9_999_999, size=254)]
        order = list(range(254))
        random.Random(trial).shuffle(order)
        for i in order:
            dc = vals[i]
            if dc > int(subtext(79, 85, TK)):
                P = sum(int(subtext(11 * j - 9, 11 * j - 3, TK)) >= dc for j in range(1, 9))
                TK = subtext(1, 89, subtext(1, 11 * P + 1, TK) + f"{dc}{1000 + i}" + subtext(11 * P + 2, 89, TK))
        got = [int(TK[1 + 11 * j:8 + 11 * j]) for j in range(8)]
        ok &= got == sorted(vals, reverse=True)[:8]
    out["topk_string_insertion_matches_sort"] = bool(ok)
    # e) códigos
    ys = rng.uniform(-300, 300, size=1000)
    codes = np.floor(ys * 1e4 + 5e6 + 0.5)
    out["code_roundtrip_max_err"] = float(np.abs(dec(codes) - ys).max())
    out["codes_always_7_digits"] = bool(all(len(str(int(c))) == 7 for c in codes))
    # f) tokenizer
    tok = Tokenizer.load(os.path.join(ROOT, "model", "final", "tokenizer.json"))
    tests = ["Olá, CAL! Qual é a CAPITAL da França?", "ÁGUA, ação, pão... 123", "emoji 🙂 fora do alfabeto"]
    out["tokenizer"] = [{"texto": t, "normalizado": normalize(t), "ids": tok.encode_text(t),
                         "decodificado": tok.decode(tok.encode_text(t)),
                         "ida_e_volta_ok": tok.decode(tok.encode_text(t)) == normalize(t)} for t in tests]
    passed = (out["dot_product_power_trick_max_rel_err"] < 1e-9 and out["softmax_stable_vs_direct_max_err"] < 1e-12
              and out["softmax_stable_ok_on_large_scores"] and out["gelu_formula_max_err"] < 1e-9
              and out["topk_string_insertion_matches_sort"] and out["code_roundtrip_max_err"] <= 5e-5
              and out["codes_always_7_digits"] and all(t["ida_e_volta_ok"] for t in out["tokenizer"]))
    out["ok"] = bool(passed)
    os.makedirs(os.path.join(ROOT, "tests", "results"), exist_ok=True)
    json.dump(out, open(os.path.join(ROOT, "tests", "results", "kernels.json"), "w", encoding="utf-8"),
              ensure_ascii=False, indent=1)
    print(json.dumps(out, ensure_ascii=False, indent=1))
    sys.exit(0 if passed else 1)


if __name__ == "__main__":
    main()
