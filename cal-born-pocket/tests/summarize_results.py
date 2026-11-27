#!/usr/bin/env python3
"""Resume os resultados medidos (tests/results/*.json) em tests/results/summary.json."""
import json
import os
import statistics

import numpy as np

R = os.path.join(os.path.dirname(os.path.abspath(__file__)), "results")


def load(n):
    p = os.path.join(R, n)
    return json.load(open(p, encoding="utf-8")) if os.path.exists(p) else None


def main():
    out = {}
    suite = load("jvm_suite.json")
    long_ = load("jvm_long.json")
    runs = (suite["runs"] if suite else []) + (long_["runs"] if long_ else [])
    pre, gen = [], []
    for r in runs:
        st = r["act_calls_per_step"]
        nprefill = len(st) - int(r["generated_tokens"]) - 1 if r["status"] == "pronto." else None
        for i, a in enumerate(st):
            (gen if a > 200 else pre).append(a)
    out["act_calls_prefill_token_median"] = statistics.median(pre[1:]) if pre else None
    out["act_calls_generated_token_median"] = statistics.median(gen) if gen else None
    # tempo de JVM por token gerado (desconta prefill proporcionalmente às chamadas act)
    ms = []
    for r in runs:
        st = r["act_calls_per_step"]
        if r["wall_ms"] > 0 and sum(st) > 0:
            per_act = r["wall_ms"] / r["act_calls"]
            ms.append(per_act * statistics.median([a for a in st if a > 200] or [0]))
    out["jvm_ms_per_generated_token_median"] = round(statistics.median(ms), 1) if ms else None
    # memória x número de clones (regressão linear)
    pts = [(r["clones"], r["heap_mb"]) for r in runs if "heap_mb" in r]
    if len(pts) >= 3:
        x = np.array([p[0] for p in pts], float)
        y = np.array([p[1] for p in pts], float)
        a, b = np.polyfit(x, y, 1)
        out["heap_mb_per_kv_clone"] = round(float(a), 3)
        out["heap_mb_intercept"] = round(float(b), 1)
        out["heap_mb_estimated_full_context_64"] = round(float(a * 64 + b), 1)
        out["heap_points"] = pts
    if suite:
        out["jvm_load_ms"] = suite["load_ms"]
        out["heap_mb_before_after_load_init"] = suite["heap_mb"]
        out["bricks_counted_by_catroid"] = suite["bricks"]
        out["scripts"] = suite["scripts"]
    cmp_ = load("jvm_vs_reference.json")
    if cmp_:
        out["jvm_vs_reference"] = {"tokenizacao": cmp_["tokenizacao_identica"], "geracao": cmp_["geracao_identica"],
                                   "max_abs_diff_x": max(r["max_abs_diff_residual_final_x"] or 0 for r in cmp_["runs"])}
    json.dump(out, open(os.path.join(R, "summary.json"), "w"), indent=1)
    print(json.dumps(out, indent=1))


if __name__ == "__main__":
    main()
