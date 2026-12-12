"""Compare two evaluation reports (before vs after a prompt / model / code change).

    python evaluation/compare.py evaluation/results/agent-v1-*.json evaluation/results/agent-v2-*.json
"""
import json
import sys
from collections import defaultdict
from pathlib import Path

HIGHER_IS_BETTER = {"task_success_rate", "consistency", "grounding_rate", "judge_win_rate_vs_baseline",
                    "tpo_fit", "color_harmony", "weather_fit", "explanation"}
LOWER_IS_BETTER = {"provider_error_rate", "avg_tool_calls", "avg_llm_calls", "latency_p50_ms", "latency_p95_ms",
                   "avg_total_tokens", "guardrail_repair_rate"}


def flat(summary):
    out = {k: v for k, v in summary.items() if isinstance(v, (int, float)) and k not in ("runs", "cases")}
    out.update(summary.get("rubric", {}))
    out.update({f"category:{k}": v for k, v in summary.get("by_category", {}).items()})
    return out


def arrow(key, a, b):
    if a is None or b is None or a == b:
        return ""
    base = key.split(":")[0]
    better = (b > a) if (base in HIGHER_IS_BETTER or key.startswith("category:")) else (b < a) if base in LOWER_IS_BETTER else None
    return "" if better is None else ("better" if better else "worse")


def case_pass(report):
    runs = defaultdict(list)
    for r in report["cases"]:
        runs[r["id"]].append(r["passed"])
    return {k: sum(v) / len(v) for k, v in runs.items()}


def main(a_path, b_path):
    a, b = (json.loads(Path(p).read_text(encoding="utf-8")) for p in (a_path, b_path))
    print(f"A = {a.get('tag')} ({a.get('model')}, {a.get('prompt_version')})")
    print(f"B = {b.get('tag')} ({b.get('model')}, {b.get('prompt_version')})\n")
    fa, fb = flat(a["summary"]), flat(b["summary"])
    print("| 지표 | A | B | 변화 |\n|---|---|---|---|")
    for k in sorted(set(fa) | set(fb), key=lambda x: (x.startswith("category:"), x)):
        va, vb = fa.get(k), fb.get(k)
        delta = f"{vb - va:+.3f}" if isinstance(va, (int, float)) and isinstance(vb, (int, float)) else ""
        print(f"| {k} | {va} | {vb} | {delta} {arrow(k, va, vb)} |")
    pa, pb = case_pass(a), case_pass(b)
    fixed = [k for k in pb if pb[k] > pa.get(k, 0)]
    broke = [k for k in pb if pb[k] < pa.get(k, 0)]
    print(f"\n개선된 케이스 ({len(fixed)}): {', '.join(fixed) or '-'}")
    print(f"나빠진 케이스 ({len(broke)}): {', '.join(broke) or '-'}")


if __name__ == "__main__":
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    main(sys.argv[1], sys.argv[2])
