"""
CAL Born — Pocket Edition 0.1 :: tokenizer subword (BPE + codificação gulosa).

Treino do vocabulário: BPE clássico (merges do par mais frequente) aplicado a
"palavras" pré-segmentadas no estilo GPT (o espaço fica grudado no início da
palavra: " casa"). Dígitos nunca são fundidos (cada dígito é um token), o que
evita ambiguidades numéricas no Pocket Code (onde "01" e "1" podem ser
comparados como números).

Codificação: maior-prefixo guloso (greedy longest match) sobre o vocabulário.
É exatamente o algoritmo implementado em blocos no Pocket Code, então o modelo
é treinado com a MESMA segmentação que o celular produz.

Tokens especiais (ids fixos):
    0 = <U>  (início da fala do usuário)
    1 = <C>  (início da resposta do CAL)
    2 = <E>  (fim da resposta)
"""
import json
import re
from collections import Counter

SPECIALS = ["<U>", "<C>", "<E>"]
U_ID, C_ID, E_ID = 0, 1, 2

# Alfabeto permitido após normalização (minúsculas do português + dígitos + pontuação).
ALPHABET = list(" abcdefghijklmnopqrstuvwxyzáàâãéêíóôõúüç0123456789.,!?:;-'\"()%")
UPPER_MAP = {c.upper(): c for c in ALPHABET if c.isalpha() and c.upper() != c}


def normalize(text: str) -> str:
    """Minúsculas + remoção de caracteres fora do alfabeto (idêntico ao Pocket Code)."""
    out = []
    for ch in text:
        ch = UPPER_MAP.get(ch, ch)
        if ch in ("\n", "\t"):
            ch = " "
        if ch in ALPHABET:
            out.append(ch)
    return "".join(out)


_PRE = re.compile(r" ?[^\W\d_]+| ?\d| ?[^\w\s]| +", re.UNICODE)


def pre_split(text):
    return _PRE.findall(text)


class Tokenizer:
    def __init__(self, vocab):
        self.vocab = list(vocab)
        self.index = {t: i for i, t in enumerate(self.vocab)}
        self.max_len = max(len(t) for t in self.vocab if t not in SPECIALS)

    # -------------------------------------------------------------- treino
    @staticmethod
    def train(texts, vocab_size):
        words = Counter()
        chars = set()
        for t in texts:
            t = normalize(t)
            chars.update(t)
            for w in pre_split(t):
                words[w] += 1
        base = sorted(chars)
        vocab = SPECIALS + base
        seqs = {w: list(w) for w in words}
        merges = []
        while len(vocab) < vocab_size:
            pairs = Counter()
            for w, n in words.items():
                s = seqs[w]
                for a, b in zip(s, s[1:]):
                    if a.strip().isdigit() or b.strip().isdigit():
                        continue
                    pairs[(a, b)] += n
            if not pairs:
                break
            (a, b), _ = pairs.most_common(1)[0]
            new = a + b
            merges.append((a, b))
            vocab.append(new)
            for w in words:
                s = seqs[w]
                i, out = 0, []
                while i < len(s):
                    if i + 1 < len(s) and s[i] == a and s[i + 1] == b:
                        out.append(new)
                        i += 2
                    else:
                        out.append(s[i])
                        i += 1
                seqs[w] = out
        tok = Tokenizer(vocab)
        tok.merges = merges
        return tok

    # -------------------------------------------------------------- uso
    def encode_text(self, text):
        """Maior-prefixo guloso sobre o texto normalizado (sem especiais)."""
        t = normalize(text)
        ids, i = [], 0
        while i < len(t):
            for L in range(min(self.max_len, len(t) - i), 0, -1):
                piece = t[i:i + L]
                j = self.index.get(piece)
                if j is not None and j >= len(SPECIALS):
                    ids.append(j)
                    i += L
                    break
            else:  # caractere fora do vocabulário (não deveria ocorrer)
                i += 1
        return ids

    def encode_dialog(self, text):
        """Codifica texto com marcadores <U>/<C>/<E> embutidos."""
        ids = []
        for part in re.split(r"(<U>|<C>|<E>)", text):
            if part in SPECIALS:
                ids.append(SPECIALS.index(part))
            elif part:
                ids.extend(self.encode_text(part))
        return ids

    def decode(self, ids):
        return "".join(self.vocab[i] for i in ids if i >= len(SPECIALS))

    def save(self, path):
        with open(path, "w", encoding="utf-8") as f:
            json.dump({
                "type": "bpe-vocab+greedy-longest-match",
                "specials": SPECIALS,
                "alphabet": ALPHABET,
                "vocab_size": len(self.vocab),
                "max_token_len": self.max_len,
                "vocab": self.vocab,
                "merges": [list(m) for m in getattr(self, "merges", [])],
            }, f, ensure_ascii=False, indent=1)

    @staticmethod
    def load(path):
        with open(path, encoding="utf-8") as f:
            d = json.load(f)
        tok = Tokenizer(d["vocab"])
        tok.merges = [tuple(m) for m in d.get("merges", [])]
        return tok
