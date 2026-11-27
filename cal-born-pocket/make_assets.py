"""
CAL Born — Pocket Edition 0.1 :: gera as imagens da interface (PNG) com Pillow.
Tema: fundo preto, elementos roxos e lilás. Palco 720x1280 (retrato).
"""
import os

from PIL import Image, ImageDraw, ImageFont

W, H = 720, 1280
BLACK = (0, 0, 0, 255)
PANEL = (11, 8, 18, 255)
PANEL_LINE = (46, 33, 71, 255)
LILAC = (201, 167, 255, 255)
PURPLE = (155, 107, 255, 255)
DEEP = (124, 58, 237, 255)
DARKBTN = (26, 19, 38, 255)
GRAY = (142, 134, 163, 255)

FONT_DIRS = ["/usr/share/fonts/opentype/inter", "/usr/share/fonts/truetype/dejavu"]


def font(size, bold=False):
    cands = (["Inter-Bold.otf", "DejaVuSans-Bold.ttf"] if bold else ["Inter-Regular.otf", "DejaVuSans.ttf"])
    for c in cands:
        for d in FONT_DIRS:
            p = os.path.join(d, c)
            if os.path.exists(p):
                return ImageFont.truetype(p, size)
    return ImageFont.load_default()


def sy(y):
    """coordenada y do palco -> y da imagem"""
    return H // 2 - y


def make_fundo(path):
    im = Image.new("RGBA", (W, H), BLACK)
    dr = ImageDraw.Draw(im)
    # faixa superior com degradê roxo -> preto
    for i in range(150):
        t = i / 150
        c = (int(40 * (1 - t)), int(18 * (1 - t)), int(72 * (1 - t)), 255)
        dr.line([(0, i), (W, i)], fill=c)
    dr.text((W // 2, 40), "CAL Born", font=font(46, True), fill=LILAC, anchor="mm")
    dr.text((W // 2, 80), "— Pocket Edition 0.1 —", font=font(24, True), fill=PURPLE, anchor="mm")
    dr.text((W // 2, 106), "modelo de linguagem neural · roda 100% em blocos, offline", font=font(17), fill=GRAY, anchor="mm")
    # painel do chat
    dr.rounded_rectangle([20, sy(486), W - 20, sy(-368)], radius=26, fill=PANEL, outline=PANEL_LINE, width=2)
    dr.line([(44, sy(-326)), (W - 44, sy(-326))], fill=PANEL_LINE, width=1)
    # rótulos da linha de configurações
    dr.text((W // 2, sy(-600)), "configurações", font=font(15), fill=GRAY, anchor="mm")
    im.save(path)


def make_box(path, w, h, fill, outline, label=None, label_color=None, size=30, radius=22, width=3, grad=None):
    im = Image.new("RGBA", (w, h), (0, 0, 0, 0))
    dr = ImageDraw.Draw(im)
    if grad:
        mask = Image.new("L", (w, h), 0)
        ImageDraw.Draw(mask).rounded_rectangle([0, 0, w - 1, h - 1], radius=radius, fill=255)
        g = Image.new("RGBA", (w, h))
        gd = ImageDraw.Draw(g)
        for x in range(w):
            t = x / max(1, w - 1)
            c = tuple(int(grad[0][i] * (1 - t) + grad[1][i] * t) for i in range(3)) + (255,)
            gd.line([(x, 0), (x, h)], fill=c)
        im.paste(g, (0, 0), mask)
        dr.rounded_rectangle([1, 1, w - 2, h - 2], radius=radius, outline=outline, width=width)
    else:
        dr.rounded_rectangle([1, 1, w - 2, h - 2], radius=radius, fill=fill, outline=outline, width=width)
    if label:
        dr.text((w // 2, h // 2), label, font=font(size, True), fill=label_color, anchor="mm")
    im.save(path)


def make_screenshot(path, fundo_path):
    im = Image.open(fundo_path).convert("RGB")
    dr = ImageDraw.Draw(im)
    lines = [("> oi, tudo bem?", (242, 238, 250)), ("cal: olá! como posso ajudar?", LILAC[:3]),
             ("> qual é a capital da frança?", (242, 238, 250)), ("cal: a capital da frança é paris.", LILAC[:3])]
    for i, (t, c) in enumerate(lines):
        dr.text((44, sy(462) + i * 64), t, font=font(25), fill=c)
    im.resize((480, 853)).save(path)


def make_all(outdir):
    os.makedirs(outdir, exist_ok=True)
    files = {
        "fundo": "fundo.png", "entrada": "caixa_texto.png", "gerar": "botao_gerar.png",
        "parar": "botao_parar.png", "limpar": "botao_limpar.png", "menos": "botao_menos.png",
        "mais": "botao_mais.png",
    }
    make_fundo(os.path.join(outdir, files["fundo"]))
    make_box(os.path.join(outdir, files["entrada"]), 680, 76, (18, 13, 28, 255), PURPLE)
    make_box(os.path.join(outdir, files["gerar"]), 210, 76, None, LILAC, "Gerar", (255, 255, 255, 255),
             grad=((124, 58, 237), (167, 120, 255)))
    make_box(os.path.join(outdir, files["parar"]), 210, 76, DARKBTN, LILAC, "Parar", LILAC)
    make_box(os.path.join(outdir, files["limpar"]), 210, 76, DARKBTN, PURPLE, "Limpar", LILAC)
    make_box(os.path.join(outdir, files["menos"]), 70, 56, DARKBTN, PURPLE, "−", LILAC, size=34, radius=16)
    make_box(os.path.join(outdir, files["mais"]), 70, 56, DARKBTN, PURPLE, "+", LILAC, size=34, radius=16)
    make_screenshot(os.path.join(outdir, "automatic_screenshot.png"), os.path.join(outdir, files["fundo"]))
    return files


if __name__ == "__main__":
    print(make_all(os.path.join(os.path.dirname(os.path.abspath(__file__)), "assets")))
