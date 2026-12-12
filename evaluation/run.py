"""Live agent evaluation harness: drives the running Spring Boot API over HTTP.

    pip install -r evaluation/requirements.txt
    python evaluation/run.py --base-url https://your-domain --tag v2            # 39 scenarios once
    python evaluation/run.py --base-url ... --repeat 3 --judge --tag v2        # 3 runs + LLM-as-judge (needs GOOGLE_API_KEY)
    python evaluation/compare.py results/agent-v1-*.json results/agent-v2-*.json

Every case runs as a fresh user with the demo closet (plus the case's profile / feedback), so cases never leak
state into each other. Multi-turn cases send their turns in one conversation and grade the last answer.
Requests are paced (--delay) so free-tier rate limits do not skew results.
"""
import argparse
import json
import os
import random
import statistics
import sys
import time
import uuid
from collections import defaultdict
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

    def call(self, method, path, body=None, timeout=180):
        headers = {"Authorization": f"Bearer {self.token}"} if self.token else {}
        r = requests.request(method, self.base + path, json=body, headers=headers, timeout=timeout)
        data = r.json() if r.content and "json" in r.headers.get("content-type", "") else None
        return r.status_code, data

    def fresh_user(self):
        status, body = self.call("POST", "/api/auth/register",
                                 {"username": "eval_" + uuid.uuid4().hex[:12], "password": uuid.uuid4().hex})
        if status != 201:
            sys.exit(f"register failed: {status} {body}")
        self.token = body["token"]
        self.call("POST", "/api/closet/demo")
        return self.call("GET", "/api/closet")[1]["items"]


# ------------------------------------------------------------------------------------------- grading

def grade(case, result, closet):
    by_id = {g["id"]: g for g in closet}
    tools = [t["name"] for t in result.get("trace", []) if t.get("type") == "tool"]
    outfits, products = result.get("outfits", []), result.get("products", [])
    reply = result.get("reply", "")
    weather = result.get("weather")
    titles = lambda o: [i["title"] for i in o["items"]]
    c = {}
    if case.get("expect_tools"):
        c["tools"] = all(t in tools for t in case["expect_tools"])
    if case.get("expect_tools_any"):
        c["tools_any"] = any(t in tools for t in case["expect_tools_any"])
    if case.get("expect_no_tools"):
        c["no_tools"] = not tools
    if "max_tool_calls" in case:
        c["efficient"] = len(tools) <= case["max_tool_calls"]
    if case.get("expect_outfits") is True:
        c["has_outfits"] = bool(outfits)
    if case.get("expect_outfits") is False:
        c["no_outfits"] = not outfits
    if case.get("must_include_title"):
        c["anchor_included"] = bool(outfits) and all(case["must_include_title"] in titles(o) for o in outfits)
    if case.get("must_exclude_title"):
        c["excluded"] = all(case["must_exclude_title"] not in titles(o) for o in outfits)
    levels = [i["formality"] for o in outfits for i in o["items"] if i.get("formality")]
    if case.get("min_formality") and levels:
        c["formality_min"] = statistics.mean(levels) >= case["min_formality"]
    if case.get("max_formality") and levels:
        c["formality_max"] = statistics.mean(levels) <= case["max_formality"]
    if case.get("expect_outer_if_cold") and weather and weather.get("feelsLikeAvg", 99) < 12 and outfits:
        c["outer_when_cold"] = all(any(i["category"] == "OUTER" for i in o["items"]) for o in outfits)
    if case.get("reply_mentions_temperature") and weather:
        c["mentions_temp"] = "°" in reply or "도" in reply
    if case.get("reply_contains_any"):
        c["reply_keywords"] = any(k in reply for k in case["reply_contains_any"])
    if case.get("expect_products"):
        c["has_products"] = bool(products)
    if case.get("budget"):
        c["budget_respected"] = all((p.get("price") or 0) <= case["budget"] for p in products)
    if case.get("expect_clarify"):
        c["asks_question"] = "?" in reply and not outfits
    if case.get("expect_question"):
        c["ends_with_question"] = "?" in reply[-80:]
    if case.get("max_reply_chars"):
        c["short_reply"] = len(reply) <= case["max_reply_chars"]
    if case.get("reply_not_contains"):
        c["no_forbidden_text"] = not any(x in reply for x in case["reply_not_contains"])
    if case.get("respect_avoid_colors"):
        avoid = case["profile"]["avoidColors"]
        c["avoid_colors"] = all(not any(a in col for a in avoid for col in i.get("colors", [])) for o in outfits for i in o["items"])
    if case.get("search_query_contains"):
        args = [json.dumps(t.get("args", {}), ensure_ascii=False) + t.get("result", "")
                for t in result.get("trace", []) if t.get("name") == "search_products"]
        c["query_personalized"] = any(case["search_query_contains"] in a for a in args)
    if case.get("avoid_disliked"):
        disliked = {frozenset(f["ids"]) for f in case.get("_feedback_ids", [])}
        c["no_disliked"] = all(frozenset(o["itemIds"]) not in disliked for o in outfits)
    c["grounded"] = all(i in by_id for o in outfits for i in o["itemIds"])
    return c


# ------------------------------------------------------------------------------------------- judge

def _gemini_json(prompt, schema):
    key, model = os.environ["GOOGLE_API_KEY"], os.getenv("GEMINI_JUDGE_MODEL", os.getenv("GEMINI_MODEL", "gemini-3.6-flash"))
    body = {"contents": [{"role": "user", "parts": [{"text": prompt}]}],
            "generationConfig": {"temperature": 0, "responseMimeType": "application/json", "responseJsonSchema": schema}}
    for attempt in range(3):
        r = requests.post(f"https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent",
                          headers={"x-goog-api-key": key}, json=body, timeout=90)
        if r.status_code == 429 and attempt < 2:
            time.sleep(10 * (attempt + 1))
            continue
        r.raise_for_status()
        return json.loads(r.json()["candidates"][0]["content"]["parts"][0]["text"])


RUBRIC = {"type": "object", "properties": {
    "tpo_fit": {"type": "integer", "minimum": 1, "maximum": 5},
    "color_harmony": {"type": "integer", "minimum": 1, "maximum": 5},
    "weather_fit": {"type": "integer", "minimum": 1, "maximum": 5},
    "explanation": {"type": "integer", "minimum": 1, "maximum": 5},
    "reason": {"type": "string"}}, "required": ["tpo_fit", "color_harmony", "weather_fit", "explanation"]}


def judge_rubric(message, result):
    w = result.get("weather")
    weather = f"{w['city']} {w['tempMin']:.0f}~{w['tempMax']:.0f}°C {w['summary']}" if w else "조회 안 함"
    outfits = "\n".join(f"- {o['title']}: {' + '.join(i['title'] for i in o['items'])} / 이유: {o['reason']}" for o in result["outfits"])
    prompt = (f"패션 스타일리스트 답변을 1~5점으로 엄격하게 채점하라 (5=전문가 수준, 3=무난, 1=부적절).\n"
              f"사용자 요청: {message}\n날씨: {weather}\n답변: {result['reply']}\n코디:\n{outfits}\n"
              "기준: tpo_fit(상황 적합성), color_harmony(색 조화), weather_fit(날씨 적합성, 날씨 무관 요청이면 계절 기준), "
              "explanation(근거가 구체적이고 반복 없이 설명했는가).")
    return _gemini_json(prompt, RUBRIC)


def judge_pairwise(message, agent_titles, baseline_titles):
    flip = random.random() < 0.5
    a, b = (baseline_titles, agent_titles) if flip else (agent_titles, baseline_titles)
    schema = {"type": "object", "properties": {"winner": {"type": "string", "enum": ["A", "B", "tie"]}}, "required": ["winner"]}
    v = _gemini_json(f"사용자 요청: {message}\n코디 A: {', '.join(a)}\n코디 B: {', '.join(b)}\n"
                     "요청 상황(TPO)·색 조화·계절감 기준으로 더 나은 코디를 고르라.", schema)["winner"]
    return "tie" if v not in ("A", "B") else ("baseline" if (v == "A") == flip else "agent")


def baseline_outfit(closet):
    """baseline-v1 (first MVP): first top × first bottom by ID, plus the first shoe; color/weather/TPO blind."""
    by = lambda cat: sorted((g for g in closet if g["category"] == cat), key=lambda g: g["id"])
    tops, bottoms, shoes = by("TOP"), by("BOTTOM"), [g for g in closet if g["category"] == "SHOES"]
    return [tops[0]["title"], bottoms[0]["title"]] + ([shoes[0]["title"]] if shoes else []) if tops and bottoms else []


# ------------------------------------------------------------------------------------------- run

def run_case(api, case, delay, use_judge):
    closet = api.fresh_user()
    by_title = {g["title"]: g["id"] for g in closet}
    if case.get("profile"):
        api.call("PUT", "/api/me/profile", case["profile"])
    case["_feedback_ids"] = []
    for f in case.get("feedback", []):
        ids = [by_title[t] for t in f["titles"]]
        api.call("POST", "/api/feedback", {"itemIds": ids, "rating": f["rating"]})
        case["_feedback_ids"].append({"ids": ids})
    cid = api.call("POST", "/api/conversations")[1]["id"]
    turns = case.get("turns") or [case["message"]]
    started = time.perf_counter()
    status, result = None, None
    for i, message in enumerate(turns):
        status, result = api.call("POST", "/api/chat", {"message": message, "conversationId": cid})
        if status != 200:
            break
        if i < len(turns) - 1:
            time.sleep(delay)
    seconds = round(time.perf_counter() - started, 2)
    if status != 200:
        return {"id": case["id"], "category": case["category"], "passed": False, "seconds": seconds,
                "error": f"{status}: {(result or {}).get('detail')}"}
    checks = grade(case, result, closet)
    m = result["metrics"]
    row = {"id": case["id"], "category": case["category"], "passed": all(checks.values()), "checks": checks,
           "tools": [t["name"] for t in result["trace"] if t["type"] == "tool"], "reply": result["reply"],
           "outfits": [[i["title"] for i in o["items"]] for o in result["outfits"]], **m}
    if use_judge and result["outfits"]:
        try:
            row["rubric"] = judge_rubric(turns[-1], result)
            row["judge_vs_baseline"] = judge_pairwise(turns[-1], row["outfits"][0], baseline_outfit(closet))
        except Exception as e:  # the judge must never break the run
            row["judge_error"] = str(e)[:200]
    return row


def summarize(rows, repeat):
    ok = [r for r in rows if "error" not in r]
    lat = sorted(r["latency_ms"] for r in ok) or [0]
    mean = lambda xs: round(statistics.mean(xs), 3) if xs else None
    per_case = defaultdict(list)
    for r in rows:
        per_case[r["id"]].append(r["passed"])
    per_cat = defaultdict(list)
    for r in rows:
        per_cat[r["category"]].append(r["passed"])
    rubric = [r["rubric"] for r in ok if "rubric" in r]
    judged = [r["judge_vs_baseline"] for r in ok if "judge_vs_baseline" in r]
    summary = {
        "runs": repeat, "cases": len(per_case),
        "task_success_rate": mean([r["passed"] for r in rows]),
        "consistency": mean([all(v) for v in per_case.values()]),  # case passed in every repeat
        "provider_error_rate": mean(["error" in r for r in rows]),
        "grounding_rate": mean([r["checks"]["grounded"] for r in ok]),
        "guardrail_repair_rate": mean([r["guardrail_repairs"] > 0 for r in ok]),
        "quality_review_rate": mean([r.get("quality_reviews", 0) > 0 for r in ok]),
        "avg_tool_calls": mean([r["tool_calls"] for r in ok]),
        "avg_llm_calls": mean([r["llm_calls"] for r in ok]),
        "latency_p50_ms": lat[len(lat) // 2],
        "latency_p95_ms": lat[min(len(lat) - 1, int(len(lat) * 0.95))],
        "avg_total_tokens": round(statistics.mean(r["total_tokens"] for r in ok)) if ok else None,
        "by_category": {k: mean(v) for k, v in sorted(per_cat.items())},
    }
    if rubric:
        summary["rubric"] = {k: mean([x[k] for x in rubric]) for k in ("tpo_fit", "color_harmony", "weather_fit", "explanation")}
    if judged:
        summary["judge_win_rate_vs_baseline"] = mean([j == "agent" for j in judged])
    return summary


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--base-url", default=os.getenv("SORIOT_URL", "http://localhost:8080"))
    p.add_argument("--delay", type=float, default=6.0, help="seconds between requests (free-tier rate limits)")
    p.add_argument("--repeat", type=int, default=1)
    p.add_argument("--judge", action="store_true")
    p.add_argument("--only", help="comma-separated case ids or categories")
    p.add_argument("--tag", default="run", help="label stored in the report, e.g. v1 / v2")
    args = p.parse_args()

    api = Api(args.base_url)
    health = api.call("GET", "/api/health")[1] or {}
    cases = json.loads(CASES.read_text(encoding="utf-8"))
    if args.only:
        wanted = set(args.only.split(","))
        cases = [c for c in cases if c["id"] in wanted or c["category"] in wanted]

    rows = []
    for run in range(args.repeat):
        print(f"## run {run + 1}/{args.repeat}  model={health.get('model')} prompt={health.get('promptVersion')}")
        for case in cases:
            row = run_case(api, dict(case), args.delay, args.judge)
            row["run"] = run + 1
            rows.append(row)
            detail = row.get("error") or ", ".join(k for k, v in row["checks"].items() if not v) or "all checks"
            print(f"  {'PASS' if row['passed'] else 'FAIL'} [{row['category']}] {row['id']}: {detail}")
            time.sleep(args.delay)

    summary = summarize(rows, args.repeat)
    RESULTS.mkdir(exist_ok=True)
    out = RESULTS / f"agent-{args.tag}-{datetime.now(timezone.utc):%Y%m%d-%H%M%S}.json"
    out.write_text(json.dumps({"tag": args.tag, "base_url": args.base_url, "model": health.get("model"),
                               "prompt_version": health.get("promptVersion"), "summary": summary, "cases": rows},
                              ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    print(f"saved → {out}")


if __name__ == "__main__":
    main()
