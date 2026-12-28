import json
from pathlib import Path

import httpx

from chufala_ai.core.settings import Settings

ROOT = Path(__file__).resolve().parents[1]
M0 = ROOT.parent / "chufala-backend/chufala-web/src/test/resources/m0"
SETTINGS = Settings("test-only", "fake-model-key", "deepseek-flash", 15.0)


def sample(name: str):
    return json.loads((ROOT / "evaluations/v1" / f"{name}.json").read_text(encoding="utf-8"))


def budget_sample():
    return json.loads((M0.parent / "budget/hangzhou.json").read_text(encoding="utf-8"))


async def completion(
    request: httpx.Request, case: str, budget_cents: int | None = None
) -> httpx.Response:
    body = json.loads(request.content)
    assert request.url == "https://api.deepseek.com/chat/completions"
    assert body["model"] == SETTINGS.model
    expected = sample("request")
    del expected["taskId"]
    if case not in ("timed", "one-day", "budget"):
        if budget_cents is not None:
            expected["budgetCents"] = budget_cents
        assert json.loads(body["messages"][1]["content"]) == expected

    itinerary = json.loads((M0 / "model.json").read_text(encoding="utf-8"))["itinerary"]
    days = itinerary["schedules"]
    match case:
        case "budget":
            fixture = budget_sample()
            prompt = json.loads(body["messages"][1]["content"])
            assert prompt["budgetCents"] == fixture["plan"]["budgetCents"]
            assert [p["id"] for p in prompt["candidates"]] == ["102", "101", "103"]
            itinerary["schedules"] = [
                {"attractionIds": row} for row in fixture["state"]["routes"]
            ]
        case "one-day":
            del days[1:]
        case "timed":
            days[1]["attractionIds"].append("15")
        case "hangzhou":
            pass
        case "short":
            days.pop()
        case "duplicate":
            days[2]["attractionIds"] = ["11"]
        case "unknown":
            days[1]["attractionIds"] = ["999"]
        case "no-tips":
            del days[0]["tips"]
        case "numeric-id":
            days[0]["attractionIds"] = [11, 12]
        case "timeout":
            raise httpx.ReadTimeout("simulated", request=request)
        case "denied":
            return httpx.Response(403, json={"error": "sensitive provider message"})
        case "format" | "missing-usage" | "unexpected-model":
            pass
        case _:
            raise AssertionError(case)
    content = "not json" if case == "format" else json.dumps(itinerary)
    return httpx.Response(
        200,
        json={
            "id": "test",
            "created": 1,
            "object": "chat.completion",
            "model": "other" if case == "unexpected-model" else SETTINGS.model,
            "choices": [
                {
                    "index": 0,
                    "message": {"role": "assistant", "content": content},
                    "finish_reason": "stop",
                }
            ],
            "usage": None
            if case == "missing-usage"
            else {
                "prompt_tokens": 123,
                "completion_tokens": 45,
                "total_tokens": 168,
            },
        },
    )
