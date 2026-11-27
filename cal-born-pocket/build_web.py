#!/usr/bin/env python3
"""
CAL Born — Pocket Edition 0.1 :: versão web (um único HTML, funciona offline).
Embute web/cal_engine.js e os MESMOS textos de pesos do .catrobat
(model/export/weights_catrobat.json) em web/app_template.html.
Saída: dist/CAL-Born-Pocket-0.1-web.html
"""
import json
import os

HERE = os.path.dirname(os.path.abspath(__file__))


def main():
    W = json.load(open(os.path.join(HERE, "model", "export", "weights_catrobat.json"), encoding="utf-8"))
    W.pop("activation_stats", None)
    wjs = json.dumps(W, ensure_ascii=False, separators=(",", ":")).replace("</", "<\\/")
    eng = open(os.path.join(HERE, "web", "cal_engine.js"), encoding="utf-8").read()
    tpl = open(os.path.join(HERE, "web", "app_template.html"), encoding="utf-8").read()
    assert "/*__ENGINE__*/" in tpl and "__WEIGHTS__" in tpl
    html = tpl.replace("/*__ENGINE__*/", eng).replace("__WEIGHTS__", wjs)
    # conteúdo da página (o publicador de Artifact adiciona doctype/head/viewport)
    art = os.path.join(HERE, "web", "artifact.html")
    open(art, "w", encoding="utf-8").write(html)
    # documento completo para abrir direto no celular (offline)
    full = ('<!doctype html>\n<html lang="pt-BR">\n<head>\n<meta charset="utf-8">\n'
            '<meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover">\n'
            '<meta name="theme-color" content="#07060b">\n</head>\n<body>\n' + html + '\n</body>\n</html>\n')
    out = os.path.join(HERE, "dist", "CAL-Born-Pocket-0.1-web.html")
    open(out, "w", encoding="utf-8").write(full)
    print(out, len(full.encode("utf-8")), "bytes;", art)


if __name__ == "__main__":
    main()
