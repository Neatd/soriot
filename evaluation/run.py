"""Live agent evaluation harness — drives the running Spring Boot API over HTTP.

    pip install -r evaluation/requirements.txt
    python evaluation/run.py                                   # against http://localhost:8080
    python evaluation/run.py --base-url https://your-domain    # against the deployed service
    python evaluation/run.py --judge                           # + pairwise LLM-as-judge vs baseline-v1 (needs GOOGLE_API_KEY)

It registers a throwaway user, loads the demo closet, sends every scenario in agent_cases.json through
POST /api/chat, grades the response (tool path, outfits, anchor item, budget, grounding), and writes a JSON
report to evaluation/results/. Requests are paced (--delay) so free-tier rate limits do not skew results.
"""
import argparse
import json
import os
import random
import statistics
import sys
import time
import uuid
from datetime import datetime, timezone
from pathlib import Path

import requests

HERE = Path(__file__).parent
CASES = HERE / "agent_cases.json"
RESULTS = HERE / "results"


class Api:
    def __init__(self, base_url: str):
        self.base = base_url.rstrip("/")
        self.token = None

    def call(self, method: str, path: str, body=None, timeout=180):
        headers = {"Authorization": f"Bearer {self.token}"} if self.token else {}
        r = requests.request(method, self.base + path, json=body, headers=headers, timeout=timeout)
        return r.status_code, (r.json() if r.content and "json" in r.headers.get("content-type", "") else None)


def grade(case: dict, result: dict, closet_ids: set) -> dict:
    tools = [t["name"] for t in result.get("trace", []) if t.get("type") == "tool"]
    outfits, products = result.get("outfits", []), result.get("products", [])
    checks = {}
    if case.get("expect_tools"):
        checks["tools"] = all(t in tools for t in case["expect_tools"])
    if case.get("expect_tools_any"):
        checks["tools_any"] = any(t in tools for t in case["expect_tools_any"])
    if case.get("expect_no_tools"):
        checks["no_tools"] = not tools
    if case.get("expect_outfits"):
        checks["has_outfits"] = bool(outfits)
    if case.get("must_include_title"):
        checks["anchor_included"] = bool(outfits) and all(
            any(i["title"] == case["must_include_title"] for i in o["items"]) for o in outfits)
    if case.get("min_formality") and outfits:
        levels = [i["formality"] for i in outfits[0]["items"] if i.get("formality")]
        checks["formality"] = bool(levels) and statistics.mean(levels) >= case["min_formality"]
    if case.get("expect_products"):
        checks["has_products"] = bool(products)
    if case.get("budget"):
        checks["budget_respected"] = all((p.get("price") or 0) <= case["budget"] for p in products)
    if case.get("expect_clarify"):
        checks["asks_question"] = "?" in result.get("reply", "") and not outfits
    checks["grounded"] = all(i in closet_ids for o in outfits for i in o["itemIds"])
    return checks


def baseline_outfit(closet: list) -> list:
    """baseline-v1 (first MVP): first top × first bottom by ID, plus the first shoe — color/weather blind."""
    by = lambda c: sorted((g for g in closet if g["category"] == c), key=lambda g: g["id"])
    tops, bottoms, shoes = by("TOP"), by("BOTTOM"), [g for g in closet if g["category"] == "SHOES"]
    if not tops or not bottoms:
        return []
    return [tops[0]["title"], bottoms[0]["title"]] + ([shoes[0]["title"]] if shoes else [])


def judge(message: str, agent: list, baseline: list) -> str:
    """Pairwise preference via Gemini with randomized order (position-bias control)."""
    key, model = os.environ["GOOGLE_API_KEY"], os.getenv("GEMINI_MODEL", "gemini-3.6-flash")
    flip = random.random() < 0.5
    a, b = (baseline, agent) if flip else (agent, baseline)
    prompt = (f"사용자 요청: {message}\n코디 A: {', '.join(a)}\n코디 B: {', '.join(b)}\n"
              "패션 스타일리스트로서 요청 상황(TPO)·색 조화·계절감 기준으로 더 나은 코디를 고르라.")
    body = {"contents": [{"role": "user", "parts": [{"text": prompt}]}],
            "generationConfig": {"temperature": 0, "responseMimeType": "application/json", "responseJsonSchema": {
                "type": "object", "properties": {"winner": {"type": "string", "enum": ["A", "B", "tie"]},
                                                 "reason": {"type": "string"}}, "required": ["winner"]}}}
    r = requests.post(f"https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent",
                      headers={"x-goog-api-key": key}, json=body, timeout=60)
    r.raise_for_status()
    winner = json.loads(r.json()["candidates"][0]["content"]["parts"][0]["text"])["winner"]
    if winner not in ("A", "B"):
        return "tie"
    return "baseline" if (winner == "A") == flip else "agent"


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--base-url", default=os.getenv("SORIOT_URL", "http://localhost:8080"))
    p.add_argument("--delay", type=float, default=6.0, help="seconds between cases (free-tier rate limits)")
    p.add_argument("--judge", action="store_true")
    args = p.parse_args()

    api = Api(args.base_url)
    status, body = api.call("POST", "/api/auth/register", {"username": "eval_" + uuid.uuid4().hex[:10],
                                                          "password": uuid.uuid4().hex})
    if status != 201:
        sys.exit(f"register failed: {status} {body}")
    api.token = body["token"]
    api.call("POST", "/api/closet/demo")
    closet = api.call("GET", "/api/closet")[1]["items"]
    closet_ids = {g["id"] for g in closet}
    _, health = api.call("GET", "/api/health")

    rows, judgments = [], []
    for case in json.loads(CASES.read_text(encoding="utf-8")):
        cid = api.call("POST", "/api/conversations")[1]["id"]
        started = time.perf_counter()
        status, result = api.call("POST", "/api/chat", {"message": case["message"], "conversationId": cid})
        seconds = round(time.perf_counter() - started, 2)
        if status != 200:
            rows.append({"id": case["id"], "passed": False, "error": f"{status}: {(result or {}).get('detail')}", "seconds": seconds})
            print(f"  ✗ {case['id']}: HTTP {status} {(result or {}).get('detail')}")
        else:
            checks = grade(case, result, closet_ids)
            m = result["metrics"]
            row = {"id": case["id"], "passed": all(checks.values()), "checks": checks,
                   "tools": [t["name"] for t in result["trace"] if t["type"] == "tool"], "reply": result["reply"],
                   "outfits": [o["itemIds"] for o in result["outfits"]], **m}
            if args.judge and result["outfits"]:
                titles = [i["title"] for i in result["outfits"][0]["items"]]
                row["judge"] = judge(case["message"], titles, baseline_outfit(closet))
                judgments.append(row["judge"])
            rows.append(row)
            print(f"  {'✓' if row['passed'] else '✗'} {case['id']}: {checks} ({m['latency_ms']}ms, {m['total_tokens']} tok)")
        time.sleep(args.delay)

    ok = [r for r in rows if "error" not in r]
    lat = sorted(r["latency_ms"] for r in ok) or [0]
    summary = {
        "task_success_rate": round(sum(r["passed"] for r in rows) / len(rows), 3),
        "provider_error_rate": round(sum("error" in r for r in rows) / len(rows), 3),
        "grounding_rate": round(sum(r["checks"]["grounded"] for r in ok) / len(ok), 3) if ok else None,
        "guardrail_repair_rate": round(sum(r["guardrail_repairs"] > 0 for r in ok) / len(ok), 3) if ok else None,
        "avg_tool_calls": round(statistics.mean(r["tool_calls"] for r in ok), 2) if ok else None,
        "latency_p50_ms": lat[len(lat) // 2],
        "latency_p95_ms": lat[min(len(lat) - 1, int(len(lat) * 0.95))],
        "avg_total_tokens": round(statistics.mean(r["total_tokens"] for r in ok)) if ok else None,
    }
    if judgments:
        summary["judge_vs_baseline"] = {k: judgments.count(k) for k in ("agent", "baseline", "tie")}
        summary["judge_win_rate"] = round(judgments.count("agent") / len(judgments), 3)

    RESULTS.mkdir(exist_ok=True)
    out = RESULTS / f"agent-{datetime.now(timezone.utc):%Y%m%d-%H%M%S}.json"
    out.write_text(json.dumps({"base_url": args.base_url, "model": health.get("model"), "summary": summary, "cases": rows},
                              ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    print(f"saved → {out}")


if __name__ == "__main__":
    main()
