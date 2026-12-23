import asyncio
import json
import logging
from dataclasses import replace

import httpx
import pytest
from fastapi.testclient import TestClient
from fixtures import ROOT, SETTINGS, completion, sample
from test_workflow import PATH
from test_workflow import payload as advance_payload

from chufala_ai.main import create_app


def test_export():
    assert (
        json.loads((ROOT / "openapi-v1.json").read_text(encoding="utf-8"))
        == create_app(SETTINGS).openapi()
    )


@pytest.mark.parametrize(
    "settings",
    [
        replace(SETTINGS, model="qwen"),
        replace(SETTINGS, model_key=""),
        replace(SETTINGS, service_token=""),
        replace(SETTINGS, service_token="invalid token"),
    ],
)
def test_no_fallback(settings):
    with TestClient(create_app(settings)) as client:
        assert client.get("/live").status_code == 200
        assert client.get("/ready").status_code == 503
        assert client.post(PATH, json=advance_payload()).status_code == 503


@pytest.mark.parametrize(
    "case, status, error",
    [
        ("hangzhou", 200, None),
        ("no-tips", 200, None),
        ("missing-usage", 200, None),
        ("short", 502, "day_count"),
        ("duplicate", 502, "duplicate_id"),
        ("unknown", 502, "unknown_id"),
        ("format", 502, "invalid_format"),
        ("numeric-id", 502, "invalid_format"),
        ("timeout", 504, "model_timeout"),
        ("denied", 502, "provider_error"),
        ("unexpected-model", 502, "unexpected_model"),
    ],
)
def test_model_replay(case, status, error, caplog):
    calls = []

    async def provider(request: httpx.Request):
        calls.append(request.url)
        return await completion(request, case)

    caplog.set_level(logging.INFO, logger="uvicorn.error.selection")
    with TestClient(create_app(SETTINGS, httpx.MockTransport(provider))) as client:
        assert client.get("/ready").status_code == 200
        payload = advance_payload()
        assert client.post(PATH, json=payload).status_code == 401
        response = client.post(PATH, json=payload, headers={"Authorization": "Bearer test-only"})
    assert len(calls) == 1
    assert response.status_code == status
    if error:
        assert response.json() == {"error": error}
    else:
        expected = sample("response")
        if case == "no-tips":
            expected["schedules"][0]["tips"] = ["", ""]
        if case == "missing-usage":
            expected["usage"] = {"inputTokens": None, "outputTokens": None}
        reply = response.json()
        assert reply["taskId"] == expected["taskId"]
        assert reply["state"]["schedules"] == expected["schedules"]
        assert reply["usage"] == expected["usage"]
        assert reply["nextStep"] == "WeatherInquiry"
    assert "taskId=hangzhou" in caplog.text
    assert f"failure={error or 'none'}" in caplog.text
    for private in (
        "杭州",
        "历史文化",
        "sensitive provider message",
        "fake-model-key",
        "test-only",
    ):
        assert private not in caplog.text


@pytest.mark.parametrize(
    "field,value",
    [
        ("taskId", 123),
        ("taskId", "unsafe\nlog"),
        ("dayNum", 15),
        ("people", 0),
        ("startDate", "2030-04-01T00:00:00Z"),
        ("budgetCents", 1.5),
        ("budgetCents", "100"),
        ("model", "other"),
        ("candidates", [sample("request")["candidates"][0]] * 2),
    ],
)
def test_strict_contract(field, value):
    payload = advance_payload()
    if field == "candidates":
        payload["state"]["attractions"] = [dict(item, position=None) for item in value]
    elif field == "taskId":
        payload[field] = value
    else:
        payload["plan"][field] = value
    with TestClient(
        create_app(SETTINGS, httpx.MockTransport(lambda _: httpx.Response(500)))
    ) as client:
        response = client.post(PATH, json=payload, headers={"Authorization": "Bearer test-only"})
        assert response.status_code == 422
        assert response.json() == {"error": "invalid_request"}


def test_total_deadline():
    async def stalled(_: httpx.Request) -> httpx.Response:
        await asyncio.sleep(5)
        raise AssertionError("not interrupted")

    with TestClient(
        create_app(replace(SETTINGS, timeout=0.05), httpx.MockTransport(stalled))
    ) as client:
        response = client.post(
            PATH, json=advance_payload(), headers={"Authorization": "Bearer test-only"}
        )
        assert response.status_code == 504
        assert response.json() == {"error": "model_timeout"}
