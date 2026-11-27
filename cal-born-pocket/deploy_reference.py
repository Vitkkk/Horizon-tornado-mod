"""
CAL Born — Pocket Edition 0.1 :: referência numérica do modelo IMPLANTADO.

Lê exatamente os mesmos textos de pesos que vão para o projeto .catrobat
(weights_catrobat.json) e executa, em float64, a MESMA sequência de operações
que os blocos do Pocket Code executam (incluindo a quantização das saídas das
projeções em códigos de 7 dígitos, o KV cache compartilhado entre camadas, a
softmax estável com subtração do máximo e o top-k por inserção ordenada).

É usada para:
  * medir a perda do modelo implantado (quantizado) contra o modelo float;
  * comparar token a token com a execução do projeto Catrobat (emulador Python
    e interpretador oficial do Catroid rodando na JVM).
"""
import json
import math

import numpy as np

GELU_A = 1.5957691216057308
GELU_B = 0.0713548162726008


def gelu_cal(h):
    with np.errstate(over="ignore"):
        return h / (1.0 + np.exp(-GELU_A * h - GELU_B * h ** 3))


class Matrix:
    def __init__(self, m):
        self.K, self.rows, self.rowlen = m["K"], m["rows"], m["rowlen"]
        data = m["data"]
        self.s2 = np.zeros(self.rows)
        self.b2 = np.zeros(self.rows)
        self.c = np.zeros((self.rows, self.K))
        for r in range(self.rows):
            row = data[r * self.rowlen:(r + 1) * self.rowlen]
            self.s2[r] = float(row[:12])
            self.b2[r] = float(row[12:22])
            self.c[r] = [int(row[22 + 2 * k:24 + 2 * k]) for k in range(self.K)]

    def codes(self, e, H, r0=0, r1=None):
        """Código de 7 dígitos por linha: round(s2*(ln prod e^c - H) + b2)."""
        r1 = self.rows if r1 is None else r1
        lnp = self.c[r0:r1] @ np.log(e)
        return np.floor(self.s2[r0:r1] * (lnp - H) + self.b2[r0:r1] + 0.5)


class Embedding:
    def __init__(self, m, d):
        self.rows, self.rowlen = m["rows"], m["rowlen"]
        data = m["data"]
        self.E = np.zeros((self.rows, d))
        for r in range(self.rows):
            row = data[r * self.rowlen:(r + 1) * self.rowlen]
            s = float(row[:12])
            self.E[r] = [s * (int(row[12 + 2 * k:14 + 2 * k]) - 49) for k in range(d)]


def dec(code):
    return (code - 5_000_000) / 10_000


class DeployModel:
    def __init__(self, path):
        with open(path, encoding="utf-8") as f:
            self.j = json.load(f)
        cfg = self.j["config"]
        self.cfg = cfg
        self.d, self.L, self.H = cfg["d_model"], cfg["n_layers"], cfg["n_heads"]
        self.dh = self.d // self.H
        self.ctx = cfg["ctx"]
        self.alpha = self.j["alpha"]
        self.eps = self.j["ln_eps"]
        self.M = {k: Matrix(v) for k, v in self.j["matrices"].items()}
        self.EMB = Embedding(self.j["EMB"], self.d)
        self.POS = Embedding(self.j["POS"], self.d)
        self.vocab = self.j["vocab"]
        self.reset()

    def reset(self):
        self.KE, self.Vc = [], []

    @property
    def T(self):
        return len(self.KE)

    def _ln_e(self, x):
        mu = x.sum() / self.d
        var = (x ** 2).sum() / self.d - mu ** 2
        r = self.alpha["ln"] / math.sqrt(var + self.eps)
        return np.exp(r * (x - mu))

    def step(self, tid, full=True, all_logits=False):
        """Processa o token `tid` na posição T. full=False: só K/V (prefill)."""
        x = self.EMB.E[tid] + self.POS.E[self.T]
        d = self.d
        e = self._ln_e(x)
        if not full:
            c = self.M["Mqkv0"].codes(e, 0.0, d, 3 * d)
            self.KE.append(np.exp(dec(c[:d])))
            self.Vc.append(dec(c[d:]))
            return None
        for li in range(self.L):
            if li == 0:
                c = self.M["Mqkv0"].codes(e, 0.0)
                q = dec(c[:d])
                self.KE.append(np.exp(dec(c[d:2 * d])))
                self.Vc.append(dec(c[2 * d:]))
            else:
                q = dec(self.M[f"Mq{li}"].codes(e, 0.0))
            KE = np.array(self.KE)            # [T, d]
            V = np.array(self.Vc)
            o = np.zeros(d)
            for h in range(self.H):
                sl = slice(h * self.dh, (h + 1) * self.dh)
                s = np.log(KE[:, sl]) @ q[sl]  # = ln prod KE^q
                m = s.max()
                w = np.exp(s - m)
                o[sl] = (w @ V[:, sl]) / w.sum()
            ea = np.exp(self.alpha["ao"] * o)
            Ha = 49.0 * np.log(ea).sum()
            x = x + dec(self.M[f"Mo{li}"].codes(ea, Ha))
            e = self._ln_e(x)
            hcode = self.M[f"Mf1{li}"].codes(e, 0.0)
            g = gelu_cal(dec(hcode))
            ef = np.exp(self.alpha["ff"] * g)
            Hf = 49.0 * np.log(ef).sum()
            x = x + dec(self.M[f"Mf2{li}"].codes(ef, Hf))
            if li + 1 < self.L:
                e = self._ln_e(x)
        e = self._ln_e(x)
        hc = self.M["Mh"].codes(e, 0.0)       # todas as linhas
        self.last_x = x
        if all_logits:
            return dec(hc)
        return hc

    @staticmethod
    def topk_from_codes(hc, k=8, first=2):
        """Top-k como no Pocket Code: ignora ids 0 e 1 (<U>, <C>), ordem decrescente."""
        ids = list(range(first, len(hc)))
        ids.sort(key=lambda i: (-hc[i], i))
        return [(int(hc[i]), i) for i in ids[:k]]

    @staticmethod
    def sample(top, temperature, k, u):
        """u in [0,1). Retorna id. temperature<=0.05 -> guloso."""
        if temperature <= 0.05:
            return top[0][1]
        c0 = top[0][0]
        p = [math.exp((c - c0) / (10000.0 * temperature)) if j < k else 0.0
             for j, (c, _) in enumerate(top)]
        u = u * sum(p)
        acc = 0.0
        for j, (c, i) in enumerate(top):
            acc += p[j]
            if u < acc:
                return i
        return top[-1][1]
