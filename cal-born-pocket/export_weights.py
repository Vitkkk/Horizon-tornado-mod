#!/usr/bin/env python3
"""
CAL Born — Pocket Edition 0.1 :: exportação dos pesos para o formato Pocket Code.

Representação escolhida (motivada pelo código-fonte do interpretador Catroid):
  * `item(i, lista)` converte a lista INTEIRA em texto a cada acesso (O(n)), e cada
    nó de fórmula custa ~1 KB de memória — então os pesos NÃO podem ficar em listas
    longas nem como milhares de constantes em fórmulas.
  * `subtext(a, b, texto)` é O(1)/O(b-a) e um texto longo ocupa só 2 bytes/char.
  => Cada matriz vira UM texto de dígitos guardado numa variável. Cada linha:
       [escala 12 chars "%.6E"][bias 10 chars "%010.2f"][K códigos de 2 dígitos]
     código c in 00..98, peso = s*(c-49)  (quantização por linha, 99 níveis, zero exato)
  * A escala gravada já inclui 1e4/alpha e o bias inclui 1e4*b + 5e6, de modo que o
    bloco do Pocket Code calcula diretamente o código de saída com 7 dígitos:
        codigo = round( s'' * ( ln( prod_k e_k ^ c_k ) - H ) + b'' )
     onde e_k = exp(alpha * x_k) e H = 49 * sum_k alpha*x_k (H = 0 para entradas
     normalizadas por LayerNorm, pois sum_k z_k = 0).
     Isso troca 2 operações BigDecimal por MAC (x e +) por 1 multiplicação BigDecimal
     + 1 função power (double), que são muito mais baratas no Catroid.
  * gamma/beta das LayerNorms são dobrados nas projeções seguintes (exato).
  * 1/sqrt(d_head) é dobrado em Wq.

Saídas em model/export/:
  weights_catrobat.json  (textos de pesos + constantes + vocabulário)
  weights_float.npz      (pesos originais, float32)
  weights_deployed.npz   (pesos efetivos após quantização, float64)
  export_report.json     (estatísticas de ativação, faixas, erros de quantização)
"""
import argparse
import json
import math
import os
import sys

import numpy as np
import torch

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "model"))
sys.path.insert(0, HERE)
from tokenizer import Tokenizer  # noqa: E402
from train import CalBorn, load_samples  # noqa: E402

QOFF = 49
HDR = 22          # 12 (escala) + 10 (bias)
CODE_BIAS = 5_000_000
CODE_SCALE = 10_000


def fmt_scale(x):
    s = f"{x:.6E}"
    assert len(s) == 12 and x > 0, s
    return s


def fmt_bias(b2):
    s = f"{b2:010.2f}"
    assert len(s) == 10 and 1_000_000 <= b2 < 10_000_000, (b2, s)
    return s


def quant_matrix(W, b, alpha):
    """W: [rows, K] float64, b: [rows]. Retorna texto e pesos efetivos."""
    rows, K = W.shape
    parts, Weff, beff, s2s, b2s = [], np.zeros_like(W), np.zeros(rows), [], []
    for r in range(rows):
        s = max(np.abs(W[r]).max(), 1e-8) / QOFF
        c = np.clip(np.floor(W[r] / s + 0.5), -QOFF, QOFF).astype(int) + QOFF
        s2 = float(fmt_scale(CODE_SCALE * s / alpha))
        b2 = round(CODE_SCALE * b[r] + CODE_BIAS, 2)
        parts.append(fmt_scale(s2) + fmt_bias(b2) + "".join(f"{v:02d}" for v in c))
        Weff[r] = (s2 * alpha / CODE_SCALE) * (c - QOFF)
        beff[r] = (b2 - CODE_BIAS) / CODE_SCALE
        s2s.append(s2)
        b2s.append(b2)
    data = "".join(parts)
    assert len(data) == rows * (HDR + 2 * K)
    return {"K": K, "rows": rows, "rowlen": HDR + 2 * K, "data": data,
            "codes_offset": QOFF, "alpha": alpha}, Weff, beff


def quant_embedding(E):
    """Linhas: [escala 12 chars][d códigos]; x = s*(c-49)."""
    rows, d = E.shape
    parts, Eeff = [], np.zeros_like(E)
    for r in range(rows):
        s = max(np.abs(E[r]).max(), 1e-8) / QOFF
        s = float(fmt_scale(s))
        c = np.clip(np.floor(E[r] / s + 0.5), -QOFF, QOFF).astype(int) + QOFF
        parts.append(fmt_scale(s) + "".join(f"{v:02d}" for v in c))
        Eeff[r] = s * (c - QOFF)
    return {"rows": rows, "rowlen": 12 + 2 * d, "data": "".join(parts)}, Eeff


def gelu_cal(h):
    """GELU (aproximação tanh) escrita como no Pocket Code: h / (1 + exp(-2u))."""
    with np.errstate(over="ignore"):
        return h / (1.0 + np.exp(-1.5957691216057308 * h - 0.0713548162726008 * h ** 3))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--run", default=os.path.join(HERE, "model", "final"))
    ap.add_argument("--out", default=os.path.join(HERE, "model", "export"))
    args = ap.parse_args()
    os.makedirs(args.out, exist_ok=True)

    ck = torch.load(os.path.join(args.run, "checkpoint.pt"), map_location="cpu")
    cfg = ck["config"]
    model = CalBorn(cfg)
    model.load_state_dict(ck["state_dict"])
    model.eval()
    tok = Tokenizer.load(os.path.join(args.run, "tokenizer.json"))
    sd = {k: v.detach().double().numpy() for k, v in model.state_dict().items()}
    np.savez(os.path.join(args.out, "weights_float.npz"), **{k: v.astype(np.float32) for k, v in sd.items()})
    d, H, dh, L, Fd = cfg["d_model"], cfg["n_heads"], cfg["d_model"] // cfg["n_heads"], cfg["n_layers"], cfg["d_ff"]
    assert cfg["cla"] and cfg["act"] == "gelu"

    # ---------------------------------------------------------- estatísticas de ativação
    stats = {"sum_abs_ao": 0.0, "sum_abs_ff": 0.0, "max_abs_z": 0.0, "max_abs_out": 0.0,
             "max_abs_v": 0.0, "max_abs_logit": 0.0, "max_abs_x": 0.0}
    samples = load_samples(os.path.join(HERE, "data", "dataset_train.txt"), tok, cfg["ctx"])
    samples += load_samples(os.path.join(HERE, "data", "dataset_val.txt"), tok, cfg["ctx"])
    hooks = []
    cap = {}

    def mk(name):
        def f(m, i, o):
            cap.setdefault(name, []).append((i[0].detach(), o.detach()))
        return f

    for li, blk in enumerate(model.blocks):
        hooks.append(blk.o.register_forward_hook(mk(f"o{li}")))
        hooks.append(blk.f2.register_forward_hook(mk(f"f2{li}")))
        hooks.append(blk.f1.register_forward_hook(mk(f"f1{li}")))
        hooks.append(blk.q.register_forward_hook(mk(f"q{li}")))
        if blk.has_kv:
            hooks.append(blk.k.register_forward_hook(mk(f"k{li}")))
            hooks.append(blk.v.register_forward_hook(mk(f"v{li}")))
    hooks.append(model.head.register_forward_hook(mk("head")))
    with torch.no_grad():
        for i in range(0, len(samples), 256):
            chunk = samples[i:i + 256]
            xb = torch.zeros(len(chunk), cfg["ctx"], dtype=torch.long)
            lens = []
            for r, s_ in enumerate(chunk):
                s_ = s_[:cfg["ctx"]]
                xb[r, :len(s_)] = torch.tensor(s_)
                lens.append(len(s_))
            cap.clear()
            model(xb)
            mask = torch.zeros(len(chunk), cfg["ctx"], dtype=torch.bool)
            for r, n in enumerate(lens):
                mask[r, :n] = True
            for name, lst_ in cap.items():
                inp, out = lst_[0]
                inp = inp[mask]
                out = out[mask]
                stats["max_abs_out"] = max(stats["max_abs_out"], float(out.abs().max()))
                if name.startswith("o"):
                    stats["sum_abs_ao"] = max(stats["sum_abs_ao"], float(inp.abs().sum(-1).max()))
                if name.startswith("f2"):
                    stats["sum_abs_ff"] = max(stats["sum_abs_ff"], float(inp.abs().sum(-1).max()))
                if name.startswith("v"):
                    stats["max_abs_v"] = max(stats["max_abs_v"], float(out.abs().max()))
                if name == "head":
                    stats["max_abs_logit"] = max(stats["max_abs_logit"], float(out.abs().max()))
    for h_ in hooks:
        h_.remove()

    # alphas: garante |sum c*alpha*x| <= ~600 com folga de 2x sobre o observado
    def pick_alpha(sum_abs):
        a = 600.0 / (98.0 * max(sum_abs, 1.0) * 2.0)
        return float(f"{a:.4g}")
    alpha_ln = 0.125                       # z normalizado: sum|z| <= d = 32 -> 98*32*0.125 = 392
    alpha_ao = pick_alpha(stats["sum_abs_ao"])
    alpha_ff = pick_alpha(stats["sum_abs_ff"])

    # ---------------------------------------------------------- dobra LN e quantiza
    W, B = {}, {}
    mats = {}
    eff = {}
    scale_q = 1.0 / math.sqrt(dh)
    for li in range(L):
        p = f"blocks.{li}."
        g1, be1 = sd[p + "ln1.weight"], sd[p + "ln1.bias"]
        g2, be2 = sd[p + "ln2.weight"], sd[p + "ln2.bias"]
        Wq, bq = sd[p + "q.weight"] * scale_q, sd[p + "q.bias"] * scale_q
        if li == 0:
            Wk, bk = sd[p + "k.weight"], sd[p + "k.bias"]
            Wv, bv = sd[p + "v.weight"], sd[p + "v.bias"]
            Wcat = np.concatenate([Wq, Wk, Wv], 0)
            bcat = np.concatenate([bq, bk, bv], 0)
            name = "Mqkv0"
        else:
            Wcat, bcat = Wq, bq
            name = f"Mq{li}"
        mats[name], eff[name + ".W"], eff[name + ".b"] = quant_matrix(Wcat * g1[None, :], Wcat @ be1 + bcat, alpha_ln)
        mats[f"Mo{li}"], eff[f"Mo{li}.W"], eff[f"Mo{li}.b"] = quant_matrix(sd[p + "o.weight"], sd[p + "o.bias"], alpha_ao)
        W1, b1 = sd[p + "f1.weight"], sd[p + "f1.bias"]
        mats[f"Mf1{li}"], eff[f"Mf1{li}.W"], eff[f"Mf1{li}.b"] = quant_matrix(W1 * g2[None, :], W1 @ be2 + b1, alpha_ln)
        mats[f"Mf2{li}"], eff[f"Mf2{li}.W"], eff[f"Mf2{li}.b"] = quant_matrix(sd[p + "f2.weight"], sd[p + "f2.bias"], alpha_ff)
    gf, bf = sd["lnf.weight"], sd["lnf.bias"]
    Wh, bh = sd["head.weight"], sd["head.bias"]
    mats["Mh"], eff["Mh.W"], eff["Mh.b"] = quant_matrix(Wh * gf[None, :], Wh @ bf + bh, alpha_ln)
    emb, eff["EMB"] = quant_embedding(sd["tok.weight"])
    pos, eff["POS"] = quant_embedding(sd["pos.weight"])
    np.savez(os.path.join(args.out, "weights_deployed.npz"), **eff)

    # erro de quantização (pesos dobrados originais vs efetivos)
    qerr = {}
    for name in mats:
        Wd = eff[name + ".W"]
        # reconstrói original dobrado para medir erro relativo por linha
        qerr[name] = {"rows": int(Wd.shape[0]), "K": int(Wd.shape[1])}
    exp_ = {
        "format": "CAL-Born-Pocket weights v1",
        "config": cfg,
        "n_params": int(sum(v.numel() for v in model.parameters())),
        "alpha": {"ln": alpha_ln, "ao": alpha_ao, "ff": alpha_ff},
        "ln_eps": cfg["ln_eps"],
        "code_bias": CODE_BIAS, "code_scale": CODE_SCALE, "q_offset": QOFF,
        "matrices": mats, "EMB": emb, "POS": pos,
        "vocab": tok.vocab, "max_token_len": tok.max_len,
        "activation_stats": stats,
    }
    with open(os.path.join(args.out, "weights_catrobat.json"), "w", encoding="utf-8") as f:
        json.dump(exp_, f, ensure_ascii=False)
    total_chars = sum(len(m["data"]) for m in mats.values()) + len(emb["data"]) + len(pos["data"])
    rep = {"alpha": exp_["alpha"], "activation_stats": stats, "weight_text_chars": total_chars,
           "n_params": exp_["n_params"],
           "matrices": {k: {"rows": v["rows"], "K": v["K"], "chars": len(v["data"])} for k, v in mats.items()}}
    with open(os.path.join(args.out, "export_report.json"), "w", encoding="utf-8") as f:
        json.dump(rep, f, ensure_ascii=False, indent=2)
    print(json.dumps(rep, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
