#!/usr/bin/env python3
"""
CAL Born — Pocket Edition 0.1 :: treinamento (PyTorch, CPU).

Transformer decoder-only miniaturizado (estilo GPT, pre-LayerNorm):
    token embedding + positional embedding (aprendidos)
    L blocos: LN -> atenção causal multi-cabeça (QKV, scaled dot-product, máscara causal)
              -> residual -> LN -> FFN (Linear, ReLU/GELU, Linear) -> residual
    LN final -> projeção para o vocabulário

Opção --cla: Cross-Layer Attention (KV compartilhado entre camadas, Brandon et al.
2024): só a camada 0 tem projeções K/V; as camadas seguintes reutilizam o mesmo
cache K/V. No Pocket Code isso reduz pela metade a memória do KV cache e torna o
"prefill" do prompt muito mais barato.

Opção --qat-frac: fração final do treino com quantização simulada dos pesos
(fake-quant por linha, 99 níveis, straight-through estimator) — exatamente a
mesma quantização usada na exportação para o Pocket Code.

Saídas (em --out): checkpoint.pt, config.json, train_log.json, tokenizer.json
"""
import argparse
import json
import math
import os
import random
import sys
import time

import torch
import torch.nn as nn
import torch.nn.functional as F

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "model"))
from tokenizer import Tokenizer, SPECIALS, U_ID, C_ID, E_ID  # noqa: E402

QLEVELS = 99          # códigos 00..98 com zero exato em 49
QOFF = 49


def fake_quant_rows(w):
    """Quantização simétrica por linha (99 níveis) com STE. w: [out, in]."""
    s = w.detach().abs().amax(dim=1, keepdim=True).clamp_min(1e-8) / QOFF
    q = torch.clamp(torch.round(w / s), -QOFF, QOFF) * s
    return w + (q - w).detach()


class QLinear(nn.Linear):
    qat = False

    def forward(self, x):
        w = fake_quant_rows(self.weight) if QLinear.qat else self.weight
        return F.linear(x, w, self.bias)


def ln_linear(ln, lins, x):
    """LayerNorm seguida de projeções. No modo QAT, dobra gamma/beta nos pesos
    (W*gamma, W@beta + b) e quantiza os pesos DOBRADOS por linha — exatamente o que
    export_weights.py grava no projeto Pocket Code."""
    if not QLinear.qat:
        a = ln(x)
        return [l(a) for l in lins]
    z = F.layer_norm(x, (x.shape[-1],), eps=ln.eps)
    outs = []
    for l in lins:
        wf = l.weight * ln.weight[None, :]
        bf = l.weight @ ln.bias + (l.bias if l.bias is not None else 0)
        outs.append(F.linear(z, fake_quant_rows(wf), bf))
    return outs


def fake_quant_emb(w):
    return fake_quant_rows(w) if QLinear.qat else w


class Block(nn.Module):
    def __init__(self, cfg, has_kv):
        super().__init__()
        d, F_ = cfg["d_model"], cfg["d_ff"]
        self.h = cfg["n_heads"]
        self.dh = d // self.h
        self.ln1 = nn.LayerNorm(d, eps=cfg["ln_eps"])
        self.q = QLinear(d, d)
        self.has_kv = has_kv
        if has_kv:
            self.k = QLinear(d, d)
            self.v = QLinear(d, d)
        self.o = QLinear(d, d)
        self.ln2 = nn.LayerNorm(d, eps=cfg["ln_eps"])
        self.f1 = QLinear(d, F_)
        self.f2 = QLinear(F_, d)
        self.act = cfg["act"]

    def forward(self, x, kv=None):
        B, T, D = x.shape
        if self.has_kv:
            q, k, v = ln_linear(self.ln1, [self.q, self.k, self.v], x)
            k = k.view(B, T, self.h, self.dh).transpose(1, 2)
            v = v.view(B, T, self.h, self.dh).transpose(1, 2)
            kv = (k, v)
        else:
            (q,) = ln_linear(self.ln1, [self.q], x)
        q = q.view(B, T, self.h, self.dh).transpose(1, 2)
        k, v = kv
        att = (q @ k.transpose(-2, -1)) / math.sqrt(self.dh)
        mask = torch.ones(T, T, dtype=torch.bool, device=x.device).tril()
        att = att.masked_fill(~mask, float("-inf"))
        att = att - att.amax(dim=-1, keepdim=True)        # softmax estável
        att = torch.softmax(att, dim=-1)
        y = (att @ v).transpose(1, 2).reshape(B, T, D)
        x = x + self.o(y)
        (h,) = ln_linear(self.ln2, [self.f1], x)
        h = F.relu(h) if self.act == "relu" else F.gelu(h, approximate="tanh")
        x = x + self.f2(h)
        return x, kv


class CalBorn(nn.Module):
    def __init__(self, cfg):
        super().__init__()
        self.cfg = cfg
        d = cfg["d_model"]
        self.tok = nn.Embedding(cfg["vocab_size"], d)
        self.pos = nn.Embedding(cfg["ctx"], d)
        self.blocks = nn.ModuleList(
            [Block(cfg, has_kv=(i == 0 or not cfg["cla"])) for i in range(cfg["n_layers"])])
        self.lnf = nn.LayerNorm(d, eps=cfg["ln_eps"])
        self.head = QLinear(d, cfg["vocab_size"], bias=True)
        if cfg["tied"]:
            self.head.weight = self.tok.weight
        self.apply(self._init)

    @staticmethod
    def _init(m):
        if isinstance(m, nn.Linear):
            nn.init.normal_(m.weight, std=0.08)
            if m.bias is not None:
                nn.init.zeros_(m.bias)
        elif isinstance(m, nn.Embedding):
            nn.init.normal_(m.weight, std=0.1)

    def forward(self, idx):
        B, T = idx.shape
        x = F.embedding(idx, fake_quant_emb(self.tok.weight)) + \
            fake_quant_emb(self.pos.weight)[:T][None]
        kv = None
        for blk in self.blocks:
            x, kv = blk(x, kv)
        (logits,) = ln_linear(self.lnf, [self.head], x)
        return logits

    def n_params(self):
        return sum(p.numel() for p in self.parameters())


def load_samples(path, tok, ctx):
    xs = []
    with open(path, encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line:
                continue
            ids = tok.encode_dialog(line)[: ctx + 1]
            xs.append(ids)
    return xs


def batches(samples, bs, ctx, rng):
    """Cada amostra começa na posição 0 (como no Pocket Code). Padding = -1 (ignorado)."""
    order = list(range(len(samples)))
    while True:
        rng.shuffle(order)
        for i in range(0, len(order) - bs + 1, bs):
            xb = torch.zeros(bs, ctx, dtype=torch.long)
            yb = torch.full((bs, ctx), -1, dtype=torch.long)
            for r, j in enumerate(order[i:i + bs]):
                s = samples[j]
                n = len(s) - 1
                xb[r, :n] = torch.tensor(s[:-1])
                yb[r, :n] = torch.tensor(s[1:])
            yield xb, yb


@torch.no_grad()
def evaluate(model, samples, ctx, bs=256):
    model.eval()
    tot, cnt = 0.0, 0
    for i in range(0, len(samples), bs):
        chunk = samples[i:i + bs]
        xb = torch.zeros(len(chunk), ctx, dtype=torch.long)
        yb = torch.full((len(chunk), ctx), -1, dtype=torch.long)
        for r, s in enumerate(chunk):
            n = len(s) - 1
            xb[r, :n] = torch.tensor(s[:-1])
            yb[r, :n] = torch.tensor(s[1:])
        logits = model(xb)
        loss = F.cross_entropy(logits.view(-1, logits.size(-1)), yb.view(-1), ignore_index=-1, reduction="sum")
        tot += loss.item()
        cnt += (yb >= 0).sum().item()
    model.train()
    return tot / cnt


@torch.no_grad()
def generate(model, tok, prompt, max_new=40, temperature=0.0, top_k=8, seed=0):
    g = torch.Generator().manual_seed(seed)
    ids = [U_ID] + tok.encode_text(prompt) + [C_ID]
    out = []
    ctx = model.cfg["ctx"]
    for _ in range(max_new):
        if len(ids) >= ctx:
            break
        logits = model(torch.tensor([ids]))[0, -1]
        if temperature <= 0:
            nxt = int(torch.argmax(logits))
        else:
            v, ix = torch.topk(logits, top_k)
            p = torch.softmax((v - v[0]) / temperature, dim=-1)
            nxt = int(ix[torch.multinomial(p, 1, generator=g)])
        if nxt == E_ID:
            break
        ids.append(nxt)
        out.append(nxt)
    return tok.decode(out)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default=os.path.join(HERE, "model", "run"))
    ap.add_argument("--vocab", type=int, default=256)
    ap.add_argument("--d", type=int, default=32)
    ap.add_argument("--layers", type=int, default=2)
    ap.add_argument("--heads", type=int, default=2)
    ap.add_argument("--ff", type=int, default=64)
    ap.add_argument("--ctx", type=int, default=64)
    ap.add_argument("--act", default="relu", choices=["relu", "gelu"])
    ap.add_argument("--cla", type=int, default=1)
    ap.add_argument("--tied", type=int, default=0)
    ap.add_argument("--steps", type=int, default=12000)
    ap.add_argument("--bs", type=int, default=64)
    ap.add_argument("--lr", type=float, default=4e-3)
    ap.add_argument("--wd", type=float, default=0.01)
    ap.add_argument("--qat-frac", type=float, default=0.25)
    ap.add_argument("--seed", type=int, default=1234)
    ap.add_argument("--threads", type=int, default=4)
    ap.add_argument("--eval-every", type=int, default=500)
    args = ap.parse_args()

    torch.manual_seed(args.seed)
    torch.set_num_threads(args.threads)
    rng = random.Random(args.seed)
    os.makedirs(args.out, exist_ok=True)

    train_path = os.path.join(HERE, "data", "dataset_train.txt")
    val_path = os.path.join(HERE, "data", "dataset_val.txt")
    import re
    texts = [re.sub(r"<U>|<C>|<E>", " ", l) for l in open(train_path, encoding="utf-8")]
    tok = Tokenizer.train(texts, args.vocab)
    tok.save(os.path.join(args.out, "tokenizer.json"))

    cfg = dict(vocab_size=len(tok.vocab), d_model=args.d, n_layers=args.layers, n_heads=args.heads,
               d_ff=args.ff, ctx=args.ctx, act=args.act, cla=bool(args.cla), tied=bool(args.tied),
               ln_eps=1e-5, qlevels=QLEVELS, qoff=QOFF)
    model = CalBorn(cfg)
    n_params = model.n_params()
    print(f"parâmetros treináveis: {n_params}")

    tr = load_samples(train_path, tok, args.ctx)
    va = load_samples(val_path, tok, args.ctx)
    print(f"amostras treino={len(tr)} val={len(va)} tokens treino={sum(len(s) for s in tr)}")

    decay = [p for n, p in model.named_parameters() if p.dim() >= 2]
    nodecay = [p for n, p in model.named_parameters() if p.dim() < 2]
    opt = torch.optim.AdamW([{"params": decay, "weight_decay": args.wd},
                             {"params": nodecay, "weight_decay": 0.0}], lr=args.lr, betas=(0.9, 0.98))
    warm = 300
    qat_start = int(args.steps * (1 - args.qat_frac))

    def lr_at(s):
        if s < warm:
            return args.lr * (s + 1) / warm
        p = (s - warm) / max(1, args.steps - warm)
        return args.lr * (0.05 + 0.95 * 0.5 * (1 + math.cos(math.pi * p)))

    log = {"config": cfg, "args": vars(args), "n_params": n_params, "points": []}
    gen = batches(tr, args.bs, args.ctx, rng)
    t0 = time.time()
    run_loss = None
    for step in range(args.steps + 1):
        QLinear.qat = step >= qat_start
        if step % args.eval_every == 0 or step == args.steps:
            vl = evaluate(model, va, args.ctx)
            pt = {"step": step, "train_loss": run_loss, "val_loss": vl, "qat": QLinear.qat,
                  "lr": lr_at(min(step, args.steps)), "elapsed_s": round(time.time() - t0, 1)}
            log["points"].append(pt)
            print(json.dumps(pt), flush=True)
        if step == args.steps:
            break
        for gp in opt.param_groups:
            gp["lr"] = lr_at(step)
        xb, yb = next(gen)
        logits = model(xb)
        loss = F.cross_entropy(logits.view(-1, logits.size(-1)), yb.view(-1), ignore_index=-1)
        opt.zero_grad(set_to_none=True)
        loss.backward()
        torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
        opt.step()
        run_loss = loss.item() if run_loss is None else 0.98 * run_loss + 0.02 * loss.item()

    QLinear.qat = False
    log["final_val_loss_float"] = evaluate(model, va, args.ctx)
    QLinear.qat = True
    log["final_val_loss_fakequant"] = evaluate(model, va, args.ctx)
    QLinear.qat = False
    log["train_time_s"] = round(time.time() - t0, 1)

    samples = {}
    for p in ["oi, tudo bem?", "qual é o seu nome?", "qual é a capital da frança?",
              "que som faz o gato?", "quanto é 2 mais 3?", "o que é um planeta?",
              "me diga a capital do brasil", "fale sobre o cachorro"]:
        samples[p] = generate(model, tok, p)
    log["greedy_samples"] = samples
    for k, v in samples.items():
        print(f"  {k!r} -> {v!r}")

    torch.save({"state_dict": model.state_dict(), "config": cfg}, os.path.join(args.out, "checkpoint.pt"))
    with open(os.path.join(args.out, "config.json"), "w", encoding="utf-8") as f:
        json.dump(cfg, f, indent=2)
    with open(os.path.join(args.out, "train_log.json"), "w", encoding="utf-8") as f:
        json.dump(log, f, ensure_ascii=False, indent=1)
    print(json.dumps({"n_params": n_params, "val_float": log["final_val_loss_float"],
                      "val_fq": log["final_val_loss_fakequant"], "time_s": log["train_time_s"]}))


if __name__ == "__main__":
    main()
