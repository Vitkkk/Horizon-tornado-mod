#!/usr/bin/env python3
"""Prévia do LAYOUT (composição dos PNGs + posições dos textos dos blocos ShowText).
Não é uma captura do Pocket Code: serve só para conferir o design."""
import json
import os
import sys

from PIL import Image, ImageDraw

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, ROOT)
import make_assets as ma  # noqa: E402

W, H = 720, 1280


def sy(y):
    return H // 2 - y


def paste(im, path, x, y):
    s = Image.open(path).convert("RGBA")
    im.alpha_composite(s, (W // 2 + x - s.width // 2, sy(y) - s.height // 2))


def text(dr, x, y, t, size_pct, color, align):
    f = ma.font(int(45 * size_pct / 100))
    w = dr.textlength(t, font=f)
    xx = W // 2 + x - (w if align == 2 else w / 2 if align == 1 else 0)
    dr.text((xx, sy(y)), t, font=f, fill=color)


def main(chat, out):
    A = os.path.join(ROOT, "assets")
    im = Image.open(os.path.join(A, "fundo.png")).convert("RGBA")
    for f, x, y in [("caixa_texto.png", 0, -420), ("botao_gerar.png", 228, -515), ("botao_parar.png", 0, -515),
                    ("botao_limpar.png", -228, -515), ("botao_menos.png", -300, -605), ("botao_mais.png", -110, -605),
                    ("botao_menos.png", 110, -605), ("botao_mais.png", 300, -605)]:
        paste(im, os.path.join(A, f), x, y)
    dr = ImageDraw.Draw(im)
    text(dr, -330, 514, "pronto.", 50, "#C9A7FF", 0)
    text(dr, 330, 514, "2.1 tok/s", 50, "#8E86A3", 2)
    for n, line in enumerate(chat[-13:]):
        who, t = line.split("| ", 1)
        text(dr, -320, 462 - n * 63, t, 56, "#F2EEFA" if who == "U" else "#C9A7FF", 0)
    text(dr, 0, -338, "33.728 parâmetros · contexto 28/64", 42, "#8E86A3", 1)
    text(dr, -305, -404, "toque aqui para digitar...", 56, "#F2EEFA", 0)
    text(dr, -205, -584, "temp 0.7", 46, "#C9A7FF", 1)
    text(dr, 205, -584, "máx 32", 46, "#C9A7FF", 1)
    im.convert("RGB").save(out)
    print(out)


if __name__ == "__main__":
    chat = ["U| > oi, tudo bem?", "C| cal: estou bem, obrigado! e você?", "U| > Qual é a capital da França?",
            "C| cal: a capital da frança é paris."]
    if len(sys.argv) > 1 and os.path.exists(sys.argv[1]):
        j = json.load(open(sys.argv[1], encoding="utf-8"))
        chat = j["runs"][-1]["chat_lines"] or chat
    main(chat, sys.argv[2] if len(sys.argv) > 2 else os.path.join(ROOT, "docs", "ui_layout_preview.png"))
