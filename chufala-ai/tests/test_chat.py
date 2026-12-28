import asyncio
import json
import time
from uuid import uuid4

import httpx
import pytest
from fastapi.testclient import TestClient
from fixtures import SETTINGS
from test_knowledge import CATALOG, QUESTION, search

from chufala_ai.api.chat import Chat
from chufala_ai.assistant.chat import Session
from chufala_ai.main import create_app

BASE = "/internal/v1/chat/"
AUTH = {"Authorization": "Bearer test-only"}


def execution():
    return {"messageId": "9007199254740993", "attempt": 1, "grant": str(uuid4())}


def request(**changes):
    return {
        **execution(),
        "model": "qwen",
        "question": "杭州",
        "deadlineMs": int(time.time() * 1000) + 30000,
        "history": [],
        "summary": "",
        "tripContext": "",
        "tools": [],
        "images": [],
        **changes,
    }


def unreachable(_: httpx.Request) -> httpx.Response:
    raise AssertionError("model must not run")


def test_knowledge_progress_is_opt_in_and_only_for_actual_search():
    from dataclasses import replace

    settings = replace(SETTINGS, knowledge_url="http://index.invalid", knowledge_catalog=CATALOG)
    with TestClient(create_app(settings, httpx.MockTransport(search))) as client:

        def events(question, headers):
            body = request(question=question)
            response = client.post(BASE + "stream", json=body, headers=headers)
            frames = [json.loads(line) for line in response.iter_lines()]
            for seq, frame in enumerate(frames, 1):
                assert frame["sequence"] == seq
                assert all(frame[k] == body[k] for k in ("attempt", "grant", "messageId"))
            return [(f["type"], f["payload"]) for f in frames]

        plain = events(QUESTION, AUTH)
        assert [kind for kind, _ in plain] == ["delta", "complete"]
        headers = {**AUTH, "X-Chat-Progress": "1"}
        assert events(QUESTION, headers) == [
            ("knowledge", "running"),
            ("knowledge", "done"),
            *plain,
        ]
        assert [kind for kind, _ in events("云舟馆历史", headers)] == ["delta", "complete"]
        assert events("杭州云舟馆无障碍设施", headers)[1] == ("knowledge", "empty")


@pytest.mark.parametrize(
    "changes",
    [
        {"images": ["https://example.invalid/a"]},
        {"model": "doubao", "images": ["https://example.invalid/a"] * 2},
        {"model": "doubao", "images": ["file:///x"]},
        {"model": "doubao", "images": [f"https://example.invalid/{i}" for i in range(4)]},
        {"question": "文" * 4001},
        {"userId": "1"},
        {"history": [{"role": "user", "content": "x"}]},
        {"model": "other"},
    ],
)
def test_reject_before_provider(changes):
    with TestClient(create_app(SETTINGS, httpx.MockTransport(unreachable))) as client:
        assert (
            client.post(BASE + "stream", json=request(**changes), headers=AUTH).status_code == 422
        )


def test_authority_and_deadline():
    key = execution()
    with TestClient(create_app(SETTINGS, httpx.MockTransport(unreachable))) as client:
        result = {**key, "toolCallId": "call", "result": "{}"}
        for path, body in [("stream", request()), ("stop", key), ("result", result)]:
            assert client.post(BASE + path, json=body).status_code == 401
        assert client.post(BASE + "result", json=result, headers=AUTH).status_code == 409
        assert client.post(BASE + "stop", json=key, headers=AUTH).status_code == 200
        assert client.post(BASE + "stream", json=request(**key), headers=AUTH).status_code == 409
        assert (
            client.post(BASE + "stream", json=request(deadlineMs=1), headers=AUTH).status_code
            == 409
        )
        image = request(model="doubao", images=["https://example.invalid/a"])
        assert client.post(BASE + "stream", json=image, headers=AUTH).status_code == 503


def chunk(delta, reason):
    return httpx.Response(
        200,
        text="data: "
        + json.dumps({"choices": [{"delta": delta, "finish_reason": reason}]})
        + "\n\n",
    )


@pytest.mark.parametrize(
    ("delta", "reason"),
    [
        ({"content": "长" * 32001}, "stop"),
        ({"content": "一部分"}, "length"),
        ({}, "stop"),
        (
            {
                "tool_calls": [
                    {
                        "id": "bad",
                        "index": 0,
                        "function": {"name": "confirmDraft", "arguments": "{}"},
                    }
                ]
            },
            "tool_calls",
        ),
    ],
)
def test_invalid_output(delta, reason):
    transport = httpx.MockTransport(lambda _: chunk(delta, reason))
    with TestClient(create_app(SETTINGS, transport)) as client:
        lines = client.post(BASE + "stream", json=request(), headers=AUTH).text.splitlines()
        assert [json.loads(x)["type"] for x in lines] == (
            ["delta", "failed"] if reason == "length" else ["failed"]
        )


def test_eight_tool_limit():
    calls = 0

    def provider(req: httpx.Request):
        nonlocal calls
        calls += 1
        assert json.loads(req.content)["model"] == "deepseek-flash"
        return chunk(
            {
                "tool_calls": [
                    {
                        "id": f"call_{calls}",
                        "index": 0,
                        "function": {"name": "lookup", "arguments": "{}"},
                    }
                ]
            },
            "tool_calls",
        )

    async def run():
        payload = Chat.model_validate(
            request(
                model="deepseek",
                tools=[{"name": "lookup", "description": "test", "parameters": {}}],
            )
        )
        session = Session(payload)
        async with httpx.AsyncClient(transport=httpx.MockTransport(provider)) as client:
            types = []
            async for raw in session.stream(client, SETTINGS):
                event = json.loads(raw)
                types.append(event["type"])
                if event["type"] == "toolCall":
                    session.pending[event["payload"]["toolCallId"]].set_result("{}")
            assert types == ["toolCall"] * 8 + ["failed"]
            assert not session.pending

    asyncio.run(run())
    assert calls == 9


def test_inflight_timeout():
    async def provider(_: httpx.Request):
        await asyncio.sleep(10)
        return chunk({"content": "late"}, "stop")

    async def run():
        session = Session(Chat.model_validate(request(deadlineMs=int(time.time() * 1000) + 100)))
        async with httpx.AsyncClient(transport=httpx.MockTransport(provider)) as client:
            assert [json.loads(raw)["type"] async for raw in session.stream(client, SETTINGS)] == [
                "failed"
            ]

    asyncio.run(run())


@pytest.mark.parametrize("fault", ["connect", "timeout", 429, 503])
def test_provider_unavailable(fault):
    def provider(_: httpx.Request):
        if fault == "connect":
            raise httpx.ConnectError("unreachable")
        if fault == "timeout":
            raise httpx.ReadTimeout("first delta")
        return httpx.Response(fault)

    with TestClient(create_app(SETTINGS, httpx.MockTransport(provider))) as client:
        event = json.loads(client.post(BASE + "stream", json=request(), headers=AUTH).text)
        assert (event["type"], event["payload"]) == ("failed", "unavailable")


def test_no_empty_success_after_tool_failure():
    responses = iter(
        [
            chunk(
                {
                    "tool_calls": [
                        {"id": "c", "index": 0, "function": {"name": "lookup", "arguments": "{}"}}
                    ]
                },
                "tool_calls",
            ),
            chunk({}, "stop"),
        ]
    )

    async def run():
        chat = Chat.model_validate(
            request(tools=[{"name": "lookup", "description": "test", "parameters": {}}])
        )
        session = Session(chat)
        transport = httpx.MockTransport(lambda _: next(responses))
        async with httpx.AsyncClient(transport=transport) as client:
            types = []
            async for raw in session.stream(client, SETTINGS):
                event = json.loads(raw)
                types.append(event["type"])
                if event["type"] == "toolCall":
                    session.pending["c"].set_result('{"error":"tool_unavailable"}')
            assert types == ["toolCall", "failed"]
            assert not session.pending

    asyncio.run(run())
