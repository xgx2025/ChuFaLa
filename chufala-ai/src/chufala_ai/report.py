"""Aggregate content-free Java/Python M7 events for one run and one environment."""

import argparse
import json
import math
from collections import Counter, defaultdict
from collections.abc import Iterable
from decimal import Decimal
from pathlib import Path
from typing import Any

Row = dict[str, Any]


def read_events(files: list[Path]) -> Iterable[Row]:
    for file in files:
        with file.open(encoding="utf-8-sig", errors="replace") as source:
            for number, line in enumerate(source, 1):
                _, marker, text = line.partition("m7_event ")
                if marker:
                    try:
                        yield json.loads(text)
                    except ValueError:
                        raise ValueError(f"malformed event at line {number}") from None


def cost(call: Row, prices: list[Row]) -> tuple[str, Decimal] | None:
    if call.get("usage") != "complete" or call.get("modelMatch") is False:
        return None
    matches = [
        p
        for p in prices
        if (p["provider"], p["model"]) == (call["provider"], call["model"])
        and p["fromMs"] <= call["startedMs"] < p["untilMs"]
    ]
    if len(matches) != 1:
        return None
    price = matches[0]
    if price.get("unit") != "tokens" or call["provider"] == "qwen":
        return None
    for field in ("input", "output", "cached"):
        if field in price:
            rate = Decimal(price[field])
            if not rate.is_finite() or rate < 0:
                return None
    tokens = call["inputTokens"]
    total = Decimal(price["output"]) * call["outputTokens"]
    if "cached" in price:
        cached = call.get("cachedTokens")
        if type(cached) is not int or not 0 <= cached <= tokens:
            return None
        total += Decimal(price["cached"]) * cached
        tokens -= cached
    return price["currency"], (total + Decimal(price["input"]) * tokens) / 1_000_000


def times(rows: list[Row], key: str) -> Row:
    values = sorted(r[key] for r in rows if r.get(key) is not None)
    return {
        "n": len(values),
        **{
            f"p{p}": values[math.ceil(len(values) * p / 100) - 1] if values else None
            for p in (50, 95)
        },
    }


def summarize(events: Iterable[Row], prices: list[Row], mode: str) -> Row:
    runs: dict[tuple[str, str], list[Row]] = defaultdict(list)
    seen: set[str] = set()
    for event in events:
        if event["eventId"] not in seen:
            seen.add(event["eventId"])
            runs[(event["flow"], event["operation"])].append(event)
    groups: dict[tuple[str, str], list[Row]] = defaultdict(list)
    models: Counter[str] = Counter()
    details = []
    for (flow, key), sequence in sorted(runs.items()):
        rows = sorted(sequence, key=lambda e: e["timestampMs"])
        starts = [e for e in rows if e["event"] == "accepted"]
        ends = [e for e in rows if e["event"] == "terminal"]
        end = ends[0] if len(ends) == 1 else {}
        route = next(
            (e["route"] for e in rows if e["event"] == "model_skip" and "route" in e),
            starts[0]["route"] if starts else "unknown",
        )
        calls: dict[str, Row] = {}
        times_started = {e["callId"]: e["timestampMs"] for e in rows if e["event"] == "model_start"}
        for e in rows:
            if e["event"] in {"model_start", "model_end"}:
                prev = calls.get(e["callId"])
                if not prev or e["event"] == "model_end":
                    calls[e["callId"]] = dict(e, startedMs=times_started.get(e["callId"]))
        totals: dict[str, Decimal] = defaultdict(Decimal)
        priced = 0
        for call in calls.values():
            models[call["model"]] += 1
            quote = cost(call, prices) if call["startedMs"] is not None else None
            if quote:
                currency, amount = quote
                totals[currency] += amount
                priced += 1
        direct = any(r["event"] == "model_skip" for r in rows)
        full = len(starts) == 1 and bool(end) and (bool(calls) or direct) and priced == len(calls)
        tools = [e for e in rows if e["event"] == "tool"]
        attempts = {e["attempt"] for e in rows if e["attempt"] > 0}
        item = {
            "flow": flow,
            "operation": key,
            "route": route,
            "accepted": len(starts),
            "status": (
                "degraded"
                if end.get("status") == "complete" and any(e["event"] == "degraded" for e in rows)
                else end.get("status", "unknown")
            )
            if len(starts) == 1
            else "unknown",
            "attempts": len(attempts),
            "firstMs": next((r["elapsedMs"] for r in rows if r["event"] == "first"), None),
            "elapsedMs": end.get("elapsedMs"),
            "tools": len(tools),
            "toolFailures": sum(e["status"] != "returned" for e in tools),
            "calls": len(calls),
            "extraRounds": sum((c.get("round") or 1) > 1 for c in calls.values()),
            "knownUsage": sum(c.get("usage") == "complete" for c in calls.values()),
            "knownCost": dict(totals),
            "completeCost": full,
            "direct": direct,
            "models": dict(Counter(c["model"] for c in calls.values())),
            "modelCalls": [
                {
                    field: c.get(field)
                    for field in (
                        "callId",
                        "startedMs",
                        "provider",
                        "modelMatch",
                        "attempt",
                        "round",
                        "model",
                        "prompt",
                        "reason",
                        "elapsedMs",
                        "inputTokens",
                        "outputTokens",
                        "cachedTokens",
                        "usage",
                    )
                }
                for c in calls.values()
            ],
            "issues": [
                {
                    "event": e["event"],
                    "stage": e.get("stage", e.get("step")),
                    "reason": e.get("reason", e.get("status")),
                }
                for e in rows
                if e["event"] in {"deferred", "save_error", "degraded"}
                or (e["event"] in {"node_end", "stream_end"} and e.get("reason") != "none")
                or e.get("status") in {"unconfirmed", "failed", "missing", "rejected"}
            ],
        }
        for field in ("inputTokens", "outputTokens"):
            values = [c[field] for c in calls.values() if c.get(field) is not None]
            item["known" + field[0].upper() + field[1:]] = sum(values)
            item[field] = sum(values) if len(values) == len(calls) and (calls or direct) else None
        groups[(flow, route)].append(item)
        details.append(item)
    summary = []
    for (flow, route), items in sorted(groups.items()):
        amounts: dict[str, Decimal] = defaultdict(Decimal)
        for item in items:
            for currency, n in item["knownCost"].items():
                amounts[currency] += n
        ok = [x for x in items if x["status"] == "complete"]
        calls_count = sum(x["calls"] for x in items)
        tool_count = sum(x["tools"] for x in items)
        complete = all(x["completeCost"] for x in items)
        summary.append(
            {
                "flow": flow,
                "route": route,
                "operations": len(items),
                "models": dict(Counter(c["model"] for x in items for c in x["modelCalls"])),
                "prompts": dict(
                    Counter(c["prompt"] for x in items for c in x["modelCalls"] if c["prompt"])
                ),
                "usageCoverage": sum(x["knownUsage"] for x in items) / calls_count
                if calls_count
                else None,
                "toolFailureRate": sum(x["toolFailures"] for x in items) / tool_count
                if tool_count
                else None,
                "states": dict(Counter(x["status"] for x in items)),
                "retries": sum(max(0, x["attempts"] - 1) for x in items),
                "noFirst": sum(x["firstMs"] is None for x in items) if flow == "chat" else None,
                "firstMs": times(items, "firstMs"),
                "successMs": times(ok, "elapsedMs"),
                "failedMs": times([x for x in items if x["status"] == "failed"], "elapsedMs"),
                **{
                    k: sum(x[k] for x in items)
                    for k in (
                        "accepted",
                        "calls",
                        "extraRounds",
                        "direct",
                        "tools",
                        "toolFailures",
                        "knownUsage",
                        "knownInputTokens",
                        "knownOutputTokens",
                    )
                },
                **{
                    k: sum(x[k] for x in items) if all(x[k] is not None for x in items) else None
                    for k in ("inputTokens", "outputTokens")
                },
                "knownCost": dict(amounts),
                "costPerSuccess": {c: n / len(ok) for c, n in amounts.items()}
                if ok and complete
                else None,
            }
        )
    return {"mode": mode, "models": dict(models), "summary": summary, "details": details}


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mode", choices=["mock", "live"], required=True)
    parser.add_argument("--prices", type=Path)
    parser.add_argument("logs", nargs="+", type=Path)
    args = parser.parse_args()
    prices = json.loads(args.prices.read_text("utf-8"), parse_float=Decimal) if args.prices else []
    print(json.dumps(summarize(read_events(args.logs), prices, args.mode), default=str, indent=2))


if __name__ == "__main__":
    main()
