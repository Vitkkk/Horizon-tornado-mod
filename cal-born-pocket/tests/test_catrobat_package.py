#!/usr/bin/env python3
"""
Teste 2 — integridade e compatibilidade estática do pacote .catrobat.

Confere contra o CÓDIGO-FONTE OFICIAL do Catroid (checkout em $CATROID):
  * ZIP: code.xml na raiz, imagens referenciadas pelos looks presentes;
  * XML bem formado; versão da linguagem <= CURRENT_CATROBAT_LANGUAGE_VERSION;
  * todo <brick type=X> e <script type=Y> tem alias registrado no XstreamSerializer;
  * toda categoria de fórmula existe no enum Brick.BrickField;
  * todo FUNCTION/OPERATOR/SENSOR existe nos enums Functions/Operators/Sensors;
  * toda referência XStream (reference="../..") resolve para um elemento anterior;
  * toda variável/lista usada em fórmula existe (global ou local do objeto).
Uso: test_catrobat_package.py [arquivo.catrobat]   (gera tests/results/package_check.json)
"""
import json
import os
import re
import sys
import zipfile
import xml.etree.ElementTree as ET

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
CATROID = os.environ.get("CATROID")


def src(path):
    return open(os.path.join(CATROID, "catroid/src/main/java/org/catrobat/catroid", path), encoding="utf-8").read()


def enum_values(text, enum):
    m = re.search(r"enum\s+%s[^{]*\{(.*?);" % enum, text, re.S)
    body = re.sub(r"\([^)]*\)", "", m.group(1))
    return {t.strip() for t in body.replace("\n", " ").split(",") if t.strip()}


def official_sets():
    ser = src("io/XstreamSerializer.java")
    bricks = set(re.findall(r'xstream\.alias\("brick",\s*(\w+)\.class\)', ser))
    scripts = set(re.findall(r'xstream\.alias\("script",\s*(\w+)\.class\)', ser))
    fields = enum_values(src("content/bricks/Brick.java"), "BrickField")
    funcs = enum_values(src("formulaeditor/Functions.java"), "Functions")
    ops = enum_values(src("formulaeditor/Operators.java"), "Operators")
    sens = enum_values(src("formulaeditor/Sensors.java"), "Sensors")
    ver = float(re.search(r"CURRENT_CATROBAT_LANGUAGE_VERSION\s*=\s*([\d.]+)", src("common/Constants.java")).group(1))
    return bricks, scripts, fields, funcs, ops, sens, ver


def build_paths(root):
    """Caminho XStream (segmentos tag[n]) de cada elemento, em ordem de documento."""
    order, paths = [], {}

    def walk(el, path):
        paths[el] = path
        order.append(el)
        counts = {}
        for c in el:
            counts[c.tag] = counts.get(c.tag, 0) + 1
            n = counts[c.tag]
            walk(c, path + [c.tag if n == 1 else f"{c.tag}[{n}]"])
    walk(root, [root.tag])
    return order, paths


def resolve(path, ref):
    cur = list(path)
    for seg in ref.split("/"):
        if seg == "..":
            cur.pop()
        else:
            cur.append(seg)
    return cur


def main():
    pkg = sys.argv[1] if len(sys.argv) > 1 else os.path.join(ROOT, "dist", "CAL-Born-Pocket-0.1.catrobat")
    res = {"package": os.path.basename(pkg), "checks": {}, "errors": []}
    z = zipfile.ZipFile(pkg)
    names = set(z.namelist())
    res["checks"]["zip_has_code_xml"] = "code.xml" in names
    xml = z.read("code.xml")
    root = ET.fromstring(xml)
    res["checks"]["xml_well_formed"] = True
    bricks_ok, scripts_ok, fields_ok, funcs_ok, ops_ok, sens_ok, cur_ver = official_sets()
    ver = float(root.find("header/catrobatLanguageVersion").text)
    res["checks"]["language_version"] = ver
    res["checks"]["language_version_supported"] = ver <= cur_ver
    used = {"bricks": set(), "scripts": set(), "categories": set(), "functions": set(), "operators": set()}
    for b in root.iter("brick"):
        used["bricks"].add(b.get("type"))
    for sc in root.iter("script"):
        used["scripts"].add(sc.get("type"))
    for f in root.iter("formula"):
        used["categories"].add(f.get("category"))
    for el in root.iter():
        t = el.find("type")
        v = el.find("value")
        if t is not None and v is not None and t.text in ("FUNCTION", "OPERATOR", "SENSOR"):
            (used["functions"] if t.text == "FUNCTION" else used["operators"] if t.text == "OPERATOR" else
             used.setdefault("sensors", set())).add(v.text)
    bad = {
        "bricks": sorted(used["bricks"] - bricks_ok),
        "scripts": sorted(used["scripts"] - scripts_ok),
        "categories": sorted(used["categories"] - fields_ok),
        "functions": sorted(used["functions"] - funcs_ok),
        "operators": sorted(used["operators"] - ops_ok),
        "sensors": sorted(used.get("sensors", set()) - sens_ok),
    }
    res["checks"]["unknown_types"] = bad
    res["checks"]["brick_types_used"] = sorted(used["bricks"])
    res["checks"]["script_types_used"] = sorted(used["scripts"])
    res["checks"]["functions_used"] = sorted(used["functions"])
    res["checks"]["operators_used"] = sorted(used["operators"])
    # referências XStream
    order, paths = build_paths(root)
    by_path = {"/".join(p): el for el, p in paths.items()}
    pos = {el: i for i, el in enumerate(order)}
    nref = 0
    for el in order:
        r = el.get("reference")
        if r is None:
            continue
        nref += 1
        tgt = by_path.get("/".join(resolve(paths[el], r)))
        if tgt is None or pos[tgt] >= pos[el] or tgt.get("reference") is not None:
            res["errors"].append(f"referência inválida em {'/'.join(paths[el])}: {r}")
        elif tgt.tag != el.tag and not (el.tag == "objectToClone" and tgt.tag == "object"):
            res["errors"].append(f"referência para tipo diferente: {el.tag} -> {tgt.tag}")
    res["checks"]["xstream_references"] = nref
    # variáveis e listas usadas nas fórmulas
    def defined_names(container, tag):
        out = set()
        for v in container.iter(tag):
            n = v.find(".//name")
            if n is not None:
                out.add(n.text)
        return out
    globals_v = set()
    for v in root.find("programVariableList"):
        tgt = v if v.get("reference") is None else by_path["/".join(resolve(paths[v], v.get("reference")))]
        globals_v.add(tgt.find(".//name").text)
    globals_l = set()
    for l in root.find("programListOfLists"):
        tgt = l if l.get("reference") is None else by_path["/".join(resolve(paths[l], l.get("reference")))]
        globals_l.add(tgt.find("name").text)
    missing = []
    for obj in root.iter("object"):
        local_v = set()
        for v in obj.find("userVariables"):
            tgt = v if v.get("reference") is None else by_path["/".join(resolve(paths[v], v.get("reference")))]
            local_v.add(tgt.find(".//name").text)
        for el in obj.iter():
            t = el.find("type")
            v = el.find("value")
            if t is None or v is None:
                continue
            if t.text == "USER_VARIABLE" and v.text not in local_v | globals_v:
                missing.append((obj.get("name"), "var", v.text))
            if t.text == "USER_LIST" and v.text not in globals_l:
                missing.append((obj.get("name"), "list", v.text))
    res["checks"]["undefined_data_in_formulas"] = sorted(set(missing))
    # rand(a, b) com dois literais inteiros devolve só inteiros no Catroid (isNumberWithDecimalPoint)
    int_rand = 0
    for el in root.iter():
        t, v = el.find("type"), el.find("value")
        if t is not None and v is not None and t.text == "FUNCTION" and v.text == "RAND":
            kids = [el.find("leftChild"), el.find("rightChild")]
            if all(k is not None and k.find("type").text == "NUMBER" and "." not in k.find("value").text for k in kids):
                int_rand += 1
    res["checks"]["rand_with_integer_literals"] = int_rand
    if int_rand:
        res["errors"].append("rand() com literais inteiros (amostragem quebrada)")
    # looks
    looks_missing = [lk.get("fileName") for lk in root.iter("look") if lk.get("fileName")
                     and "images/" + lk.get("fileName") not in names]
    res["checks"]["missing_look_files"] = looks_missing
    res["checks"]["objects"] = [o.get("name") for o in root.iter("object")]
    ok = (res["checks"]["zip_has_code_xml"] and res["checks"]["language_version_supported"]
          and not any(bad.values()) and not res["errors"] and not missing and not looks_missing)
    res["ok"] = ok
    os.makedirs(os.path.join(ROOT, "tests", "results"), exist_ok=True)
    json.dump(res, open(os.path.join(ROOT, "tests", "results", "package_check.json"), "w", encoding="utf-8"),
              ensure_ascii=False, indent=1)
    print(json.dumps({k: (v if k != "checks" else {kk: vv for kk, vv in v.items()
                                                   if kk not in ("brick_types_used", "functions_used", "objects")})
                      for k, v in res.items()}, ensure_ascii=False, indent=1))
    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    main()
