import json
import logging
from decimal import Decimal
from typing import Any

from chufala_ai.report import summarize
from chufala_ai.telemetry import Invocation

PRICE = {
    "provider": "deepseek",
    "model": "flash",
    "fromMs": 0,
    "untilMs": 100,
    "input": "2",
    "output": "8",
    "unit": "tokens",
    "currency": "CNY",
}


def records() -> list[dict[str, Any]]:
    base = {"flow": "chat", "operation": "9", "route": "deepseek", "timestampMs": 1, "attempt": 1}
    rows = [dict(base, event="accepted"), dict(base, event="tool", status="returned", attempt=2)]
    for i in (1, 2, 3):
        row = dict(base, callId=str(i), model="flash", provider="deepseek", attempt=min(i, 2))
        rows.append(dict(row, event="model_start"))
        rows.append(
            dict(row, event="model_end", inputTokens=i * 100, outputTokens=i * 10, usage="complete")
        )
    rows.append(dict(base, event="terminal", status="complete", elapsedMs=30))
    return [dict(r, eventId=str(i)) for i, r in enumerate(rows)]


def test_cost_includes_retry_deduplicates_and_marks_missing():
    rows = records()
    totals = summarize(reversed(rows + rows), [PRICE], "mock")["summary"][0]
    assert (totals["calls"], totals["retries"], totals["tools"]) == (3, 1, 1)
    assert (totals["inputTokens"], totals["outputTokens"]) == (600, 60)
    assert totals["costPerSuccess"] == {"CNY": Decimal("0.00168")}
    del rows[3]
    partial = summarize(rows, [PRICE], "mock")["summary"][0]
    assert partial["knownCost"] == {"CNY": Decimal("0.0014")}
    assert partial["knownUsage"] == 2 and partial["costPerSuccess"] is None
    assert partial["inputTokens"] is None and partial["knownInputTokens"] == 500
    assert partial["outputTokens"] is None and partial["knownOutputTokens"] == 50
    assert summarize(rows[:-1], [PRICE], "mock")["details"][0]["status"] == "unknown"


def test_prices_missing_or_ambiguous_and_direct():
    rows = records()
    for prices in ([], [PRICE, PRICE], [dict(PRICE, fromMs=2)], [dict(PRICE, cached="1")]):
        assert summarize(rows, prices, "mock")["summary"][0]["costPerSuccess"] is None
    direct = [rows[0], dict(rows[1], event="model_skip"), rows[-1]]
    item = summarize(direct, [], "mock")["details"][0]
    assert item["calls"] == 0 and item["direct"] and item["completeCost"]


def test_price_at_start_and_unpriced_orphan_end():
    rows = records()
    rows[3]["timestampMs"] = 100
    assert summarize(rows, [PRICE], "mock")["summary"][0]["costPerSuccess"] == {
        "CNY": Decimal("0.00168")
    }
    assert (
        summarize(rows, [dict(PRICE, input="-1")], "mock")["summary"][0]["costPerSuccess"] is None
    )
    del rows[2]
    assert summarize(rows, [PRICE], "mock")["summary"][0]["costPerSuccess"] is None


def test_degraded_is_not_a_success():
    rows = records()
    rows.append(dict(rows[0], event="degraded", eventId="fallback", reason="unverified"))
    result = summarize(rows, [PRICE], "mock")["summary"][0]
    assert result["states"] == {"degraded": 1} and result["costPerSuccess"] is None


def test_usage_conflicts_and_missing_fields(caplog):
    caplog.set_level(logging.INFO, logger="uvicorn.error.m7")
    for inputs, expected in [
        ([None], (None, 7)),
        ([4, 4], (4, 7)),
        ([None, 4], (4, 7)),
        ([4, 5, 4], (None, 7)),
    ]:
        call = Invocation("chat", "88", 1, 1, "qwen", "qwen", "chat-v2")
        for n in inputs:
            call.observe({"prompt_tokens": n, "completion_tokens": 7, "content": "PRIVATE_TEXT"})
        call.finish()
        e = json.loads(caplog.messages[-1].split("m7_event ")[1])
        assert (e["inputTokens"], e["outputTokens"]) == expected
        assert "PRIVATE_TEXT" not in caplog.text
