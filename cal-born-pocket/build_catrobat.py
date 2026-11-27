#!/usr/bin/env python3
"""
CAL Born — Pocket Edition 0.1 :: gerador do projeto Pocket Code (.catrobat).

Transforma os pesos exportados (model/export/weights_catrobat.json) num projeto
Catrobat completo, cuja inferência roda inteiramente no interpretador nativo do
Pocket Code (blocos, variáveis, listas e fórmulas; sem WebView/JS/servidor).

ARQUITETURA DO MOTOR (decidida a partir do código-fonte do Catroid):
  * Cada script executa no máximo 1 bloco por chamada de stage.act() (até ~50 por
    quadro). Logo, o trabalho é colocado em POUCOS blocos com fórmulas GRANDES e
    distribuído entre scripts PARALELOS (8 objetos "trabalhadores").
  * Operadores + - * / usam BigDecimal (caro); funções usam double (barato).
    Produto escalar: ln( prod_k power(e_k, c_k) ), com e_k = exp(alpha*x_k)
    => 1 multiplicação BigDecimal por MAC, em vez de 2.
  * item(i, lista) converte a lista inteira em texto a cada acesso; subtext() é
    O(1). Pesos ficam em textos de dígitos (2 dígitos por peso).
  * Saída de cada projeção = texto com códigos de 7 dígitos (1e-4 de resolução),
    decodificado em variáveis por blocos desenrolados (em paralelo).
  * KV cache = clones do objeto "KV": cada posição é um clone com 64 variáveis
    locais (exp(k) e v). Atenção: todos os clones calculam seus scores em paralelo,
    reduzem o máximo (softmax estável) e acumulam os valores ponderados.
    K/V são compartilhados entre as 2 camadas (Cross-Layer Attention).
  * Top-k (k=8) por inserção atômica num texto ordenado (1 bloco por inserção) e
    amostragem com temperatura sobre os 8 candidatos (softmax estável).

Uso:  python3 build_catrobat.py  [--weights model/export/weights_catrobat.json]
Saída: dist/CAL-Born-Pocket-0.1.catrobat  (+ dist/build_stats.json)
"""
import argparse
import json
import math
import os
import zipfile

from catrobat_core import (  # noqa: F401
    F, Project, Look, num, s, var, lst, sensor, fn, op, subtext, letter, join, join3, length,
    exp, ln, power, fmax, fmin, fround, sqrt, ite, item, index_of, n_items, rand, gt, ge, lt,
    le, eq, land, lor, product, total,
    SetVariable, ChangeVariable, AddItem, ReplaceItem, DeleteItem, ClearList, Repeat, RepeatUntil,
    Forever, If, IfThen, Broadcast, BroadcastWait, Wait, WaitUntil, Clone, DeleteThisClone, Ask,
    ShowText, HideText, Note, SetLook, PlaceAt, SetSize, SetTransparency, Show, Hide, StopScript,
)
import make_assets

HERE = os.path.dirname(os.path.abspath(__file__))

P = 8              # trabalhadores paralelos
TOPK = 8
ENTRY = 11         # entrada do top-k: código 7 dígitos + id "1xyz"
NL = 13            # linhas visíveis do chat
WW = 38            # largura da quebra de linha (caracteres)
CODE_BIAS = 5000000
CODE_SCALE = 10000

LILAC = "#C9A7FF"
PURPLE = "#9B6BFF"
WHITE = "#F2EEFA"
GRAY = "#8E86A3"


def lit(text):
    """Literal de texto robusto: se tiver espaço nas pontas, usa subtext sobre '#…#'
    (evita qualquer dependência de como o parser XML trata espaços nas bordas)."""
    if text != text.strip() or text == "":
        if text == "":
            return s("")
        return subtext(2, len(text) + 1, s("#" + text + "#"))
    return s(text)


def split_rows(r0, r1, parts):
    n = r1 - r0
    base, extra = divmod(n, parts)
    out, cur = [], r0
    for p in range(parts):
        c = base + (1 if p < extra else 0)
        out.append((cur, c))
        cur += c
    return out


def dec(i, y):
    """Decodifica o i-ésimo código (1-based) de 7 dígitos do texto y."""
    return op("DIVIDE", op("MINUS", subtext(7 * i - 5, 7 * i + 1, var(y)), num(CODE_BIAS)), num(CODE_SCALE))


def gelu(h):
    """GELU (aprox. tanh) = h / (1 + exp(-2u)), u = sqrt(2/pi)(h + 0.044715 h^3)."""
    return op("DIVIDE", h, op("PLUS", num(1), exp(op("MINUS", op("MULT", num(-1.5957691216057308), h),
                                                         op("MULT", num(0.0713548162726008), power(h, 3))))))


class Builder:
    def __init__(self, W):
        self.W = W
        cfg = W["config"]
        self.cfg = cfg
        self.d = cfg["d_model"]
        self.L = cfg["n_layers"]
        self.Hh = cfg["n_heads"]
        self.dh = self.d // self.Hh
        self.Fd = cfg["d_ff"]
        self.V = cfg["vocab_size"]
        self.ctx = cfg["ctx"]
        self.alpha = W["alpha"]
        self.eps = W["ln_eps"]
        self.vocab = W["vocab"]
        self.maxlen = W["max_token_len"]
        desc = ("CAL Born — Pocket Edition 0.1. Modelo de linguagem neural (Transformer decoder-only, "
                f"{W['n_params']} parâmetros) cuja inferência roda inteiramente em blocos do Pocket Code, offline.")
        self.pr = Project("CAL Born — Pocket Edition 0.1", 720, 1280, "1.12", description=desc,
                          notes="Gerado por build_catrobat.py. Pesos treinados em PyTorch e quantizados (99 níveis por linha).")
        pr = self.pr
        # ordem das variáveis globais = ordem da busca linear do Catroid: as mais usadas primeiro
        for k in range(1, max(self.d, self.Fd) + 1):
            pr.gvar(f"e{k}")
        pr.gvar("H")
        for j in range(1, self.d + 1):
            pr.gvar(f"q{j}")
        for h in range(1, self.Hh + 1):
            pr.gvar(f"M{h}")

    def g(self, name):
        return self.pr.gvar(name)

    # ------------------------------------------------------------------ sprites
    def build(self):
        pr = self.pr
        self.assets = make_assets.make_all(os.path.join(HERE, "assets"))
        fundo = pr.sprite("Fundo")
        fundo.looks.append(Look("fundo", self.assets["fundo"]))
        self.motor = pr.sprite("Motor")
        self.workers = [pr.sprite(f"Trabalhador{p + 1}") for p in range(P)]
        self.kv = pr.sprite("KV")
        self.ui = pr.sprite("Interface")
        self.build_fundo(fundo)
        self.build_workers()
        self.build_kv()
        self.build_motor()
        self.build_ui()
        return pr

    def build_fundo(self, sp):
        sc = sp.script("StartScript")
        sc.add(SetLook(sp.looks[0]))

    # ------------------------------------------------------------------ trabalhadores
    def row_template(self, K, wv, rl):
        """Fórmula do código de saída de uma linha: round(s''(ln prod e^c - H) + b'')."""
        terms = [power(var(f"e{k}"), subtext(23 + 2 * (k - 1), 24 + 2 * (k - 1), var(wv))) for k in range(1, K + 1)]
        return fround(op("PLUS", op("MULT", subtext(1, 12, var(wv)),
                                    op("MINUS", ln(product(terms)), var("H"))),
                         subtext(13, 22, var(wv))))

    def build_workers(self):
        d, Fd, V = self.d, self.Fd, self.V
        rl32 = 22 + 2 * d
        rl64 = 22 + 2 * Fd
        # trabalhos da projeção K=32 (JOB): 1=qkv0 2=kv0 3=q1 4=o 5=f1
        jobs32 = {1: (0, 3 * d), 2: (d, 3 * d), 3: (0, d), 4: (0, d), 5: (0, Fd)}
        self.jobs32 = jobs32
        splits32 = {j: split_rows(a, b, P) for j, (a, b) in jobs32.items()}
        split64 = split_rows(0, d, P)
        splith = split_rows(2, V, P)     # ids 0 e 1 (<U>, <C>) nunca são amostrados
        dims = split_rows(0, d, P)       # fatias de dimensões d (elementwise)
        a_ln, a_ao, a_ff = self.alpha["ln"], self.alpha["ao"], self.alpha["ff"]
        self.splits32, self.split64, self.splith, self.dims = splits32, split64, splith, dims
        for p, sp in enumerate(self.workers):
            w = f"w{p}"
            y = f"y{p}"
            vw, vy, vrs, vrn, vdc = [self._local(sp, nm) for nm in (w, y, f"rs{p}", f"rn{p}", f"dc{p}")]
            JOB = var("JOB")

            def chain(sel):
                f = num(sel[5])
                for j in (4, 3, 2, 1):
                    f = ite(eq(JOB, j), num(sel[j]), f)
                return f
            rs = {j: splits32[j][p][0] for j in jobs32}
            rn = {j: splits32[j][p][1] for j in jobs32}
            # --- projeção K=32
            sc = sp.script("BroadcastScript", "mv32")
            sc.add(SetVariable(vrs, chain(rs)), SetVariable(vrn, chain(rn)),
                   SetVariable(vw, subtext(op("PLUS", op("MULT", var(vrs.name), num(rl32)), num(1)),
                                           op("MULT", op("PLUS", var(vrs.name), var(vrn.name)), num(rl32)), var("MV"))),
                   SetVariable(vy, s("#")),
                   Repeat(var(vrn.name), [
                       SetVariable(vy, join(var(y), self.row_template(d, w, rl32))),
                       SetVariable(vw, subtext(rl32 + 1, length(var(w)), var(w))),
                   ]))
            # --- projeção K=64 (FFN2)
            r0, c = split64[p]
            sc = sp.script("BroadcastScript", "mv64")
            sc.add(SetVariable(vw, subtext(r0 * rl64 + 1, (r0 + c) * rl64, var("MV"))),
                   SetVariable(vy, s("#")),
                   Repeat(c, [
                       SetVariable(vy, join(var(y), self.row_template(Fd, w, rl64))),
                       SetVariable(vw, subtext(rl64 + 1, length(var(w)), var(w))),
                   ]))
            # --- projeção final para o vocabulário com top-k por inserção
            r0, c = splith[p]
            TK = var("TK")
            posn = total([ge(subtext(ENTRY * jj - 9, ENTRY * jj - 3, TK), var(vdc.name)) for jj in range(1, TOPK + 1)])
            tid = op("PLUS", num(1000 + r0 + c), op("MINUS", num(0), op("DIVIDE", length(var(w)), num(rl32))))
            insert = subtext(1, ENTRY * TOPK + 1, join3(subtext(1, op("PLUS", op("MULT", num(ENTRY), posn), num(1)), TK),
                                                        join(var(vdc.name), tid),
                                                        subtext(op("PLUS", op("MULT", num(ENTRY), posn), num(2)),
                                                                num(ENTRY * TOPK + 1), TK)))
            sc = sp.script("BroadcastScript", "mvh")
            sc.add(SetVariable(vw, subtext(r0 * rl32 + 1, (r0 + c) * rl32, var("Mh"))),
                   Repeat(c, [
                       SetVariable(vdc, self.row_template(d, w, rl32)),
                       IfThen(gt(var(vdc.name), subtext(ENTRY * TOPK - 9, ENTRY * TOPK - 3, TK)),
                              [SetVariable(self.g("TK"), insert)]),
                       SetVariable(vw, subtext(rl32 + 1, length(var(w)), var(w))),
                   ]))
            # --- decodificações (cada trabalhador cuida das linhas que calculou)
            def decode_script(msg, job_rows, fn_row, extra_after=()):
                scd = sp.script("BroadcastScript", msg)
                start, cnt = job_rows
                for i in range(1, cnt + 1):
                    scd.add(fn_row(start + i - 1, i))
                for b in extra_after:
                    scd.add(b)
                return scd

            def qkv_row(g_, i):
                if g_ < d:
                    return SetVariable(self.g(f"q{g_ + 1}"), dec(i, y))
                if g_ < 2 * d:
                    return SetVariable(self.g(f"gk{g_ - d + 1}"), exp(dec(i, y)))
                return SetVariable(self.g(f"gv{g_ - 2 * d + 1}"), dec(i, y))
            a0, ac = dims[p]
            reset_a = [SetVariable(self.g(f"A{j + 1}"), 0) for j in range(a0, a0 + ac)]
            decode_script("d_qkv0", splits32[1][p], qkv_row, reset_a)
            decode_script("d_kv0", splits32[2][p], qkv_row)
            decode_script("d_q1", splits32[3][p], lambda g_, i: SetVariable(self.g(f"q{g_ + 1}"), dec(i, y)), reset_a)
            decode_script("d_res", splits32[4][p], lambda g_, i: ChangeVariable(self.g(f"x{g_ + 1}"), dec(i, y)))
            f1r = splits32[5][p]
            prod_e = product([var(f"e{m + 1}") for m in range(f1r[0], f1r[0] + f1r[1])])
            decode_script("d_f1", f1r,
                          lambda g_, i: SetVariable(self.g(f"e{g_ + 1}"), exp(op("MULT", num(a_ff), gelu(dec(i, y))))),
                          [ChangeVariable(self.g("H"), op("MULT", num(49), ln(prod_e)))])
            # --- operações elemento a elemento na fatia de dimensões do trabalhador
            sc = sp.script("BroadcastScript", "d_emb")
            for k in range(a0, a0 + ac):
                ce = subtext(14 + 2 * k, 15 + 2 * k, var("ER"))
                cp = subtext(14 + 2 * k, 15 + 2 * k, var("PR"))
                sc.add(SetVariable(self.g(f"x{k + 1}"),
                                   op("PLUS", op("MULT", subtext(2, 13, var("ER")), op("MINUS", ce, num(49))),
                                      op("MULT", subtext(2, 13, var("PR")), op("MINUS", cp, num(49))))))
            sc = sp.script("BroadcastScript", "d_ln")
            for k in range(a0, a0 + ac):
                sc.add(SetVariable(self.g(f"e{k + 1}"),
                                   exp(op("MULT", var("r"), op("MINUS", var(f"x{k + 1}"), var("mu"))))))
            if p == 0:
                sc.add(SetVariable(self.g("H"), 0))
            sc = sp.script("BroadcastScript", "d_ao")
            for k in range(a0, a0 + ac):
                h = k // self.dh + 1
                sc.add(SetVariable(self.g(f"e{k + 1}"),
                                   exp(op("MULT", num(a_ao), op("DIVIDE", var(f"A{k + 1}"), var(f"Z{h}"))))))
            sc.add(ChangeVariable(self.g("H"), op("MULT", num(49),
                                                    ln(product([var(f"e{k + 1}") for k in range(a0, a0 + ac)])))))

    def _local(self, sp, name):
        from catrobat_core import UserVariable
        v = UserVariable(name)
        sp.vars.append(v)
        return v

    # ------------------------------------------------------------------ KV cache (clones)
    def build_kv(self):
        sp = self.kv
        d, dh, Hh = self.d, self.dh, self.Hh
        kk = [self._local(sp, f"kk{j}") for j in range(1, d + 1)]
        vv = [self._local(sp, f"vv{j}") for j in range(1, d + 1)]
        sh = [self._local(sp, f"s{h}") for h in range(1, Hh + 1)]
        isc = self._local(sp, "isc")
        nscr = 4
        per = d // nscr
        ws = [self._local(sp, f"w{c}") for c in "abcd"]
        # captura (só o original; clones herdam os valores ao serem criados)
        for c in range(8):
            sc = sp.script("BroadcastScript", "kv_cap")
            body = []
            for j in range(c * 8, c * 8 + 8):
                if j < d:
                    body.append(SetVariable(kk[j], var(f"gk{j + 1}")))
                else:
                    body.append(SetVariable(vv[j - d], var(f"gv{j - d + 1}")))
            sc.add(IfThen(eq(var("isc"), 0), body))
        sp.script("WhenClonedScript").add(SetVariable(isc, 1))
        sp.script("BroadcastScript", "kv_save").add(IfThen(eq(var("isc"), 0), [Clone(sp)]))
        sp.script("BroadcastScript", "kv_clear").add(DeleteThisClone())
        # scores + máximo (um script por cabeça, em paralelo)
        for h in range(Hh):
            terms = [power(var(f"kk{j + 1}"), var(f"q{j + 1}")) for j in range(h * dh, (h + 1) * dh)]
            sc = sp.script("BroadcastScript", "att_s")
            sc.add(SetVariable(sh[h], ln(product(terms))),
                   SetVariable(self.g(f"M{h + 1}"), fmax(var(f"M{h + 1}"), var(f"s{h + 1}"))))
        # pesos exp(s-M) e acumulação ponderada dos valores (4 scripts paralelos)
        for c in range(nscr):
            j0 = c * per
            h = j0 // dh
            sc = sp.script("BroadcastScript", "att_v")
            sc.add(SetVariable(ws[c], exp(op("MINUS", var(f"s{h + 1}"), var(f"M{h + 1}")))))
            if j0 % dh == 0:
                sc.add(ChangeVariable(self.g(f"Z{h + 1}"), var(ws[c].name)))
            for j in range(j0, j0 + per):
                sc.add(ChangeVariable(self.g(f"A{j + 1}"), op("MULT", var(ws[c].name), var(f"vv{j + 1}"))))

    # ------------------------------------------------------------------ motor
    def ln_stats(self):
        d = self.d
        xs = [var(f"x{k}") for k in range(1, d + 1)]
        mu = op("DIVIDE", total(xs), num(d))
        sq = op("DIVIDE", total([power(x, 2) for x in xs]), num(d))
        return [SetVariable(self.g("mu"), mu),
                SetVariable(self.g("r"), op("DIVIDE", num(self.alpha["ln"]),
                                             sqrt(op("PLUS", op("MINUS", sq, power(var("mu"), 2)), num(self.eps)))))]

    def build_motor(self):
        sp = self.motor
        pr = self.pr
        d, L, Hh, V = self.d, self.L, self.Hh, self.V
        W = self.W
        g = self.g
        # ---------------- init (carregamento do modelo)
        sc = sp.script("StartScript")
        sc.add(SetVariable(g("pronto"), 0), SetVariable(g("busy"), 1),
               SetVariable(g("status"), s("carregando modelo...")))
        mats = list(W["matrices"].items()) + [("EMB", W["EMB"]), ("POS", W["POS"])]
        for i, (name, m) in enumerate(mats):
            sc.add(SetVariable(g(name), s(m["data"])),
                   SetVariable(g("status"), s(f"carregando pesos {i + 1}/{len(mats)}...")))
        sc.add(SetVariable(g("status"), s("carregando vocabulário...")))
        voc = pr.glist("VOC")
        sc.add(ClearList(voc))
        for t in self.vocab:
            sc.add(AddItem(voc, lit(t)))
        upc, lowc = pr.glist("MAIUSC"), pr.glist("MINUSC")
        sc.add(ClearList(upc), ClearList(lowc))
        import sys; sys.path.insert(0, os.path.join(HERE, "model")); from tokenizer import ALPHABET
        for ch in ALPHABET:
            if ch.isalpha() and ch.upper() != ch:
                sc.add(AddItem(upc, s(ch.upper())), AddItem(lowc, s(ch)))
        for name, val in (("T", 0), ("temp", 0.7), ("maxr", 32), ("topk", TOPK), ("stop", 0),
                          ("tps", 0), ("gen", 0)):
            sc.add(SetVariable(g(name), val))
        sc.add(SetVariable(g("entrada"), s("")),
               BroadcastWait("kv_clear"),
               SetVariable(g("status"), s("modelo carregado. toque na caixa para digitar.")),
               SetVariable(g("pronto"), 1), SetVariable(g("busy"), 0),
               Broadcast("ui_info"))

        # ---------------- um passo de prefill (só K/V da camada 0; CLA)
        def emb_bricks():
            rle, rlp = W["EMB"]["rowlen"], W["POS"]["rowlen"]
            return [SetVariable(g("ER"), join(s("#"), subtext(op("PLUS", op("MULT", var("tid"), num(rle)), num(1)),
                                                              op("MULT", op("PLUS", var("tid"), num(1)), num(rle)), var("EMB")))),
                    SetVariable(g("PR"), join(s("#"), subtext(op("PLUS", op("MULT", var("T"), num(rlp)), num(1)),
                                                              op("MULT", op("PLUS", var("T"), num(1)), num(rlp)), var("POS")))),
                    BroadcastWait("d_emb")]

        def mv(job, matrix, msg="mv32"):
            out = []
            if job is not None:
                out.append(SetVariable(g("JOB"), job))
            if matrix is not None:
                out.append(SetVariable(g("MV"), var(matrix)))
            out.append(BroadcastWait(msg))
            return out

        sc = sp.script("BroadcastScript", "pre")
        sc.add(*emb_bricks(), *self.ln_stats(), BroadcastWait("d_ln"), *mv(2, "Mqkv0"),
               BroadcastWait("d_kv0"), BroadcastWait("kv_cap"), BroadcastWait("kv_save"),
               ChangeVariable(g("T"), 1))

        # ---------------- passo completo (camadas + projeção final + amostragem)
        sc = sp.script("BroadcastScript", "passo")
        sc.add(*emb_bricks())
        for li in range(L):
            sc.add(*self.ln_stats(), BroadcastWait("d_ln"))
            if li == 0:
                sc.add(*mv(1, "Mqkv0"), BroadcastWait("d_qkv0"), BroadcastWait("kv_cap"))
            else:
                sc.add(*mv(3, f"Mq{li}"), BroadcastWait("d_q1"))
            for h in range(1, Hh + 1):
                sc.add(SetVariable(g(f"M{h}"), -1e9), SetVariable(g(f"Z{h}"), 0))
            sc.add(BroadcastWait("att_s"), BroadcastWait("att_v"), SetVariable(g("H"), 0),
                   BroadcastWait("d_ao"), *mv(4, f"Mo{li}"), BroadcastWait("d_res"),
                   *self.ln_stats(), BroadcastWait("d_ln"), *mv(5, f"Mf1{li}"),
                   SetVariable(g("H"), 0), BroadcastWait("d_f1"),
                   *mv(None, f"Mf2{li}", "mv64"), BroadcastWait("d_res"))
        sc.add(*self.ln_stats(), BroadcastWait("d_ln"),
               SetVariable(g("TK"), s("#" + "10000001000" * TOPK)), BroadcastWait("mvh"))
        # amostragem: softmax estável com temperatura sobre os top-k
        TK = var("TK")
        code = [subtext(ENTRY * j - 9, ENTRY * j - 3, TK) for j in range(1, TOPK + 1)]
        ids = [op("MINUS", subtext(ENTRY * j - 2, ENTRY * j + 1, TK), num(1000)) for j in range(1, TOPK + 1)]
        pv = [g(f"p{j}") for j in range(1, TOPK + 1)]
        greedy = [SetVariable(g("tid"), ids[0])]
        samp = []
        for j in range(TOPK):
            samp.append(SetVariable(pv[j], ite(le(num(j + 1), var("topk")),
                                               exp(op("DIVIDE", op("MINUS", code[j], code[0]),
                                                      op("MULT", num(CODE_SCALE), var("temp")))), num(0))))
        # literais com ponto decimal: rand(0, 1) com inteiros devolve só 0 ou 1 no Catroid
        samp.append(SetVariable(g("u"), op("MULT", rand(F("NUMBER", "0.0"), F("NUMBER", "1.0")),
                                           total([var(v.name) for v in pv]))))
        sel = ids[TOPK - 1]
        for j in range(TOPK - 2, -1, -1):
            sel = ite(lt(var("u"), total([var(pv[t].name) for t in range(j + 1)])), ids[j], sel)
        samp.append(SetVariable(g("tid"), sel))
        sc.add(If(le(var("temp"), num(0.05)), greedy, samp),
               BroadcastWait("kv_save"), ChangeVariable(g("T"), 1))

        # ---------------- geração (disparada pelo botão "Gerar")
        ctx = self.ctx
        sc = sp.script("BroadcastScript", "gerar")
        sc.add(SetVariable(g("busy"), 1), SetVariable(g("stop"), 0),
               SetVariable(g("status"), s("tokenizando...")),
               # normalização: minúsculas + remove caracteres fora do vocabulário
               SetVariable(g("norm"), s("#")), SetVariable(g("ci"), 1),
               Repeat(length(var("entrada")), [
                   # letter() direto (uma variável converteria "2" no número 2.0)
                   SetVariable(g("norm"), join(var("norm"),
                                               ite(gt(index_of(letter(var("ci"), var("entrada")), "MAIUSC"), 0),
                                                   item(index_of(letter(var("ci"), var("entrada")), "MAIUSC"), "MINUSC"),
                                                   ite(gt(index_of(letter(var("ci"), var("entrada")), "VOC"), 3),
                                                       letter(var("ci"), var("entrada")), s(""))))),
                   ChangeVariable(g("ci"), 1)]))
        # tokenização gulosa por maior prefixo
        Lf = num(1)
        for Ln in range(2, self.maxlen + 1):
            Lf = ite(gt(index_of(subtext(var("ti"), op("PLUS", var("ti"), num(Ln - 1)), var("norm")), "VOC"), 3),
                     num(Ln), Lf)
        sc.add(SetVariable(g("TB"), s("#")), SetVariable(g("ti"), 2), SetVariable(g("nt"), 0),
               RepeatUntil(gt(var("ti"), length(var("norm"))), [
                   SetVariable(g("Lm"), Lf),
                   SetVariable(g("TB"), join(var("TB"), op("PLUS", num(999), index_of(
                       subtext(var("ti"), op("MINUS", op("PLUS", var("ti"), var("Lm")), num(1)), var("norm")), "VOC")))),
                   ChangeVariable(g("ti"), var("Lm")),
                   ChangeVariable(g("nt"), 1)]),
               IfThen(eq(var("nt"), 0), [SetVariable(g("busy"), 0),
                                         SetVariable(g("status"), s("digite uma mensagem primeiro.")),
                                         StopScript(0)]))
        # gerenciamento da janela de contexto
        sc.add(IfThen(gt(op("PLUS", var("T"), op("PLUS", var("nt"), op("PLUS", num(3), var("maxr")))), num(ctx)), [
            BroadcastWait("kv_clear"), SetVariable(g("T"), 0),
            SetVariable(g("uiline"), s("— contexto reiniciado —")), BroadcastWait("ui_aviso")]),
            IfThen(gt(op("PLUS", var("nt"), op("PLUS", num(3), var("maxr"))), num(ctx)), [
                SetVariable(g("nt"), op("MINUS", num(ctx - 3), var("maxr"))),
                SetVariable(g("TB"), join(s("#"), subtext(op("PLUS", op("MINUS", length(var("TB")), op("MULT", num(4), var("nt"))), num(1)),
                                                          length(var("TB")), var("TB"))))]),
            BroadcastWait("ui_user"))
        # sequência alimentada: [<E> se houver contexto] <U> prompt <C>
        sc.add(SetVariable(g("FD"), join(s("#"), join(ite(gt(var("T"), 0), s("1002"), s("")),
                                                      join(s("1000"), join(subtext(2, length(var("TB")), var("TB")), s("1001")))))),
               SetVariable(g("nf"), op("DIVIDE", op("MINUS", length(var("FD")), num(1)), num(4))),
               SetVariable(g("fi"), 1),
               Repeat(op("MINUS", var("nf"), num(1)), [
                   SetVariable(g("tid"), op("MINUS", subtext(op("MINUS", op("MULT", num(4), var("fi")), num(2)),
                                                            op("PLUS", op("MULT", num(4), var("fi")), num(1)), var("FD")), num(1000))),
                   SetVariable(g("status"), join(s("lendo prompt "), join(var("fi"), join(s("/"), op("MINUS", var("nf"), num(1)))))),
                   BroadcastWait("pre"),
                   ChangeVariable(g("fi"), 1)]),
               SetVariable(g("tid"), 1), SetVariable(g("gen"), 0), SetVariable(g("t0"), sensor("TIMER")),
               SetVariable(g("RESP"), s("")), SetVariable(g("IDS"), s("#")),
               SetVariable(g("status"), s("gerando...")), BroadcastWait("ui_cal"),
               RepeatUntil(lor(lor(eq(var("stop"), 1), eq(var("tid"), 2)),
                               lor(ge(var("gen"), var("maxr")), ge(var("T"), num(ctx)))), [
                   BroadcastWait("passo"),
                   IfThen(land(gt(var("tid"), 2), eq(var("stop"), 0)), [
                       ChangeVariable(g("gen"), 1),
                       SetVariable(g("tokstr"), item(op("PLUS", var("tid"), num(1)), "VOC")),
                       SetVariable(g("RESP"), join(var("RESP"), var("tokstr"))),
                       SetVariable(g("IDS"), join(var("IDS"), op("PLUS", var("tid"), num(1000)))),
                       SetVariable(g("tps"), op("DIVIDE", fround(op("DIVIDE", op("MULT", num(100), var("gen")),
                                                                 fmax(num(0.001), op("MINUS", sensor("TIMER"), var("t0"))))), num(100))),
                       BroadcastWait("ui_tok")])]),
               SetVariable(g("status"), ite(eq(var("stop"), 1), s("geração interrompida."), s("pronto."))),
               SetVariable(g("busy"), 0), Broadcast("ui_info"))

        # ---------------- limpar contexto
        sc = sp.script("BroadcastScript", "limpar")
        sc.add(IfThen(eq(var("busy"), 0), [
            SetVariable(g("busy"), 1), BroadcastWait("kv_clear"), SetVariable(g("T"), 0),
            BroadcastWait("ui_clear"), SetVariable(g("status"), s("contexto limpo.")),
            SetVariable(g("busy"), 0), Broadcast("ui_info")]))

        # documentação (script que nunca é disparado; serve de comentário no editor)
        doc = sp.script("BroadcastScript", "documentacao")
        for line in [
            "CAL Born — Pocket Edition 0.1: Transformer decoder-only (2 camadas, d=32, 2 cabeças, FFN 64, ctx 64, vocab 256).",
            "Pesos: textos de dígitos (2 por peso, 99 níveis por linha). Cada linha: escala(12) bias(10) códigos.",
            "Produto escalar: ln(produto de power(e_k, código_k)), e_k = exp(alpha*x_k). 1 multiplicação por MAC.",
            "Trabalhador1..8 calculam as linhas das projeções em paralelo; KV = clones (uma posição por clone).",
            "Atenção: scores em paralelo nos clones, softmax estável (subtrai o máximo), soma ponderada dos valores.",
            "Amostragem: top-k (k=8) mantido em texto ordenado + temperatura. Tokenizer: BPE com maior-prefixo guloso.",
        ]:
            doc.add(Note(line))

    # ------------------------------------------------------------------ interface
    def build_ui(self):
        pr = self.pr
        g = self.g
        ui = self.ui
        A = self.assets
        chatu, chatc = pr.glist("CHATU"), pr.glist("CHATC")
        rows_u = [g(f"lu{n}") for n in range(1, NL + 1)]
        rows_c = [g(f"lc{n}") for n in range(1, NL + 1)]
        top_y, step = 462, 63
        sc = ui.script("StartScript")
        for n in range(NL):
            sc.add(SetVariable(rows_u[n], s("")), SetVariable(rows_c[n], s("")))
        sc.add(ClearList(chatu), ClearList(chatc),
               SetVariable(g("infotxt"), s("")), SetVariable(g("entvis"), s("toque aqui para digitar...")),
               SetVariable(g("temptxt"), s("")), SetVariable(g("maxtxt"), s("")), SetVariable(g("tpstxt"), s("")))
        sc.add(ShowText(g("status"), -330, 514, 50, LILAC, 0),
               ShowText(g("tpstxt"), 330, 514, 50, GRAY, 2),
               ShowText(g("infotxt"), 0, -338, 42, GRAY, 1))
        for n in range(NL):
            y = top_y - n * step
            sc.add(ShowText(rows_u[n], -320, y, 56, WHITE, 0), ShowText(rows_c[n], -320, y, 56, LILAC, 0))
        sc.add(ShowText(g("entvis"), -305, -404, 56, WHITE, 0),
               ShowText(g("temptxt"), -205, -584, 46, LILAC, 1),
               ShowText(g("maxtxt"), 205, -584, 46, LILAC, 1))
        # ---- texto informativo / indicadores
        info = ui.script("BroadcastScript", "ui_info")
        info.add(SetVariable(g("infotxt"), join(s(f"{self.W['n_params']:,}".replace(",", ".") + " parâmetros · contexto "),
                                                 join(var("T"), s(f"/{self.ctx}")))),
                 SetVariable(g("temptxt"), join(s("temp "), var("temp"))),
                 SetVariable(g("maxtxt"), join(s("máx "), var("maxr"))),
                 SetVariable(g("tpstxt"), join(var("tps"), lit(" tok/s"))))
        # ---- desenho das linhas do chat a partir das listas
        draw = ui.script("BroadcastScript", "ui_draw")
        for n in range(NL):
            idx = op("PLUS", n_items("CHATU"), num(n + 1 - NL))
            draw.add(SetVariable(rows_u[n], item(idx, "CHATU")), SetVariable(rows_c[n], item(idx, "CHATC")))
        draw.add(Broadcast("ui_info"))
        trim = [RepeatUntil(le(n_items("CHATU"), num(NL)), [DeleteItem(chatu, 1), DeleteItem(chatc, 1)])]

        def wrap_bricks(target, other):
            """Acrescenta tokstr à linha atual (lista target) com quebra por palavra."""
            tl = n_items(target.name)
            starts_space = eq(letter(1, var("tokstr")), lit(" "))
            return [If(land(gt(op("PLUS", length(var("cur")), length(var("tokstr"))), num(WW)), starts_space), [
                SetVariable(g("cur"), subtext(2, length(var("tokstr")), var("tokstr"))),
                AddItem(target, var("cur")), AddItem(other, s(""))], [
                SetVariable(g("cur"), join(var("cur"), var("tokstr"))),
                ReplaceItem(target, tl, var("cur"))])]
        # mensagem do usuário (a partir dos tokens, como o modelo vê)
        sc = ui.script("BroadcastScript", "ui_user")
        sc.add(SetVariable(g("cur"), lit("> ")), AddItem(chatu, var("cur")), AddItem(chatc, s("")),
               SetVariable(g("ui"), 1),
               Repeat(var("nt"), [
                   SetVariable(g("tokstr"), item(op("MINUS", subtext(op("MINUS", op("MULT", num(4), var("ui")), num(2)),
                                                                     op("PLUS", op("MULT", num(4), var("ui")), num(1)), var("TB")), num(999)), "VOC")),
                   *wrap_bricks(chatu, chatc), ChangeVariable(g("ui"), 1)]),
               *trim, Broadcast("ui_draw"))
        sc = ui.script("BroadcastScript", "ui_cal")
        sc.add(SetVariable(g("cur"), lit("cal: ")), AddItem(chatc, var("cur")), AddItem(chatu, s("")),
               *trim, Broadcast("ui_draw"))
        sc = ui.script("BroadcastScript", "ui_tok")
        sc.add(*wrap_bricks(chatc, chatu), *trim, Broadcast("ui_draw"))
        sc = ui.script("BroadcastScript", "ui_aviso")
        sc.add(AddItem(chatc, var("uiline")), AddItem(chatu, s("")), *trim, Broadcast("ui_draw"))
        sc = ui.script("BroadcastScript", "ui_clear")
        sc.add(ClearList(chatu), ClearList(chatc), BroadcastWait("ui_draw"))

        # ---- botões
        def button(name, look_key, x, y, on_tap):
            sp = pr.sprite(name)
            lk = Look(name.lower(), A[look_key])
            sp.looks.append(lk)
            sp.script("StartScript").add(SetLook(lk), PlaceAt(x, y), Show())
            t = sp.script("WhenScript")
            t.add(SetTransparency(40), *on_tap, Wait(0.12), SetTransparency(0))
            return sp

        button("CaixaTexto", "entrada", 0, -420, [
            IfThen(land(eq(var("busy"), 0), eq(var("pronto"), 1)), [
                Ask(s("Mensagem para o CAL Born:"), g("entrada")),
                SetVariable(g("entvis"), ite(gt(length(var("entrada")), num(34)),
                                             join(subtext(1, 33, var("entrada")), s("…")), var("entrada")))])])
        button("BotaoGerar", "gerar", 228, -515, [
            IfThen(land(eq(var("busy"), 0), eq(var("pronto"), 1)), [
                IfThen(eq(length(var("entrada")), 0), [Ask(s("Mensagem para o CAL Born:"), g("entrada"))]),
                SetVariable(g("entvis"), s("toque aqui para digitar...")),
                Broadcast("gerar")])])
        button("BotaoParar", "parar", 0, -515, [SetVariable(g("stop"), 1)])
        button("BotaoLimpar", "limpar", -228, -515, [Broadcast("limpar")])
        button("TempMenos", "menos", -300, -605, [
            SetVariable(g("temp"), op("DIVIDE", fmax(num(0), op("MINUS", fround(op("MULT", var("temp"), num(10))), num(1))), num(10))),
            Broadcast("ui_info")])
        button("TempMais", "mais", -110, -605, [
            SetVariable(g("temp"), op("DIVIDE", fmin(num(15), op("PLUS", fround(op("MULT", var("temp"), num(10))), num(1))), num(10))),
            Broadcast("ui_info")])
        button("MaxMenos", "menos", 110, -605, [
            SetVariable(g("maxr"), fmax(num(4), op("MINUS", var("maxr"), num(4)))), Broadcast("ui_info")])
        button("MaxMais", "mais", 300, -605, [
            SetVariable(g("maxr"), fmin(num(48), op("PLUS", var("maxr"), num(4)))), Broadcast("ui_info")])


def build(weights_path, out_path):
    with open(weights_path, encoding="utf-8") as f:
        W = json.load(f)
    b = Builder(W)
    pr = b.build()
    xml = pr.to_xml()
    os.makedirs(os.path.dirname(out_path), exist_ok=True)
    with zipfile.ZipFile(out_path, "w", zipfile.ZIP_DEFLATED) as z:
        z.writestr("code.xml", xml)
        for key, fname in b.assets.items():
            z.write(os.path.join(HERE, "assets", fname), "images/" + fname)
        z.write(os.path.join(HERE, "assets", "automatic_screenshot.png"), "automatic_screenshot.png")
        z.writestr("sounds/", "")
    st = pr.stats()
    st.update({"xml_bytes": len(xml.encode("utf-8")), "catrobat_bytes": os.path.getsize(out_path),
               "n_params": W["n_params"], "workers": P, "topk": TOPK})
    kvn = st["nodes_per_sprite"]["KV"]
    st["kv_clone_nodes"] = kvn
    st["estimated_formula_heap_mb_static"] = round(st["formula_nodes"] * 1.2 / 1024, 1)
    st["estimated_formula_heap_mb_full_ctx"] = round((st["formula_nodes"] + kvn * W["config"]["ctx"]) * 1.2 / 1024, 1)
    with open(os.path.join(os.path.dirname(out_path), "build_stats.json"), "w") as f:
        json.dump(st, f, indent=2, ensure_ascii=False)
    return xml, st


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--weights", default=os.path.join(HERE, "model", "export", "weights_catrobat.json"))
    ap.add_argument("--out", default=os.path.join(HERE, "dist", "CAL-Born-Pocket-0.1.catrobat"))
    args = ap.parse_args()
    xml, st = build(args.weights, args.out)
    print(json.dumps(st, indent=2, ensure_ascii=False))


if __name__ == "__main__":
    main()
