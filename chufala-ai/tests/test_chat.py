import asyncio
import json
import time
from uuid import uuid4

import httpx
import pytest
from chat_fixture import frame
from fastapi.testclient import TestClient
from fixtures import SETTINGS
from test_knowledge import CATALOG, QUESTION, search

from chufala_ai.api.chat import Chat
from chufala_ai.assistant.brief import lookup_label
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


def test_thinking_snapshots_are_opt_in_bounded_and_separate_from_text(caplog):
    chunks = (
        frame({"reasoning_content": " "})
        + frame({"reasoning_content": "private-example 步"})
        + frame({"reasoning_content": "行，步行"})
        + frame({"reasoning_content": "天气、预算和门票"})
        + frame({"content": "沿湖散步即可。"})
        + frame({"reasoning_content": "private-example"})
        + frame({}, "stop")
    )
    transport = httpx.MockTransport(lambda _: httpx.Response(200, content=chunks))
    with TestClient(create_app(SETTINGS, transport)) as client:

        def events(headers):
            response = client.post(BASE + "stream", json=request(model="deepseek"), headers=headers)
            assert "private-example" not in response.text
            rows = [json.loads(line) for line in response.iter_lines()]
            assert [row["sequence"] for row in rows] == list(range(1, len(rows) + 1))
            return [(row["type"], row["payload"]) for row in rows]

        plain = [("delta", "沿湖散步即可。"), ("complete", "")]
        assert events({**AUTH, "X-Chat-Progress": "1"}) == plain
        rows = events({**AUTH, "X-Chat-Thinking": "1"})
        assert rows[-2:] == plain
        assert [kind for kind, _ in rows[:-2]] == ["thinking"] * 4
        summaries = [payload for _, payload in rows[:-2]]
        topics = ["TRANSIT", "WEATHER", "BUDGET"]
        assert [s["topics"] for s in summaries] == [[], ["TRANSIT"], topics, topics]
        assert all(s["elapsedMs"] is None for s in summaries[:-1])
        assert 0 <= summaries[-1]["elapsedMs"] <= 300000
        assert "private-example" not in caplog.text


@pytest.mark.parametrize(
    ("deltas", "expected"),
    [
        ([{"content": "天气"}], ["delta", "complete"]),
        ([{"reasoning_content": "  ", "content": "步行"}], ["delta", "complete"]),
        ([{"reasoning_content": "天气", "content": "步行"}], ["thinking", "delta", "complete"]),
        ([{"reasoning_content": "景点"}], ["thinking", "failed"]),
    ],
)
def test_thinking_is_neither_required_nor_sufficient_for_an_answer(deltas, expected):
    chunks = b"".join(frame(delta) for delta in deltas) + frame({}, "stop")
    transport = httpx.MockTransport(lambda _: httpx.Response(200, content=chunks))
    with TestClient(create_app(SETTINGS, transport)) as client:
        response = client.post(
            BASE + "stream",
            json=request(model="deepseek"),
            headers={**AUTH, "X-Chat-Thinking": "1"},
        )
        assert [json.loads(line)["type"] for line in response.iter_lines()] == expected


@pytest.mark.parametrize(
    "mode", ["stream", "http", "timeout", "malformed", "filtered", "private", "legacy", "no_signal"]
)
def test_public_brief_stream_is_separate_and_optional(mode, caplog):
    question = "查询一下我的订单详情" if mode == "private" else "带老人去西湖散步，怎样比较省力？"
    calls = []

    async def provider(req):
        body = json.loads(req.content)
        calls.append(body)
        if "tools" in body:
            chunks = b"" if mode == "no_signal" else frame({"reasoning_content": "private-example"})
            return httpx.Response(200, content=chunks + frame({"content": "沿湖走。"}, "stop"))
        if mode == "http":
            return httpx.Response(429)
        if mode == "timeout":
            raise httpx.ReadTimeout("slow")
        if mode == "malformed":
            return httpx.Response(200, content=b"data: not-json\n\n")
        if mode == "filtered":
            return httpx.Response(200, content=frame({"content": "内部工具信息，"}, "stop"))
        return httpx.Response(
            200,
            content=frame({"reasoning_content": "private-example"})
            + frame({"content": "考虑到老人同行，"})
            + frame({"content": "优先选择平缓的路线。"})
            + frame({}, "stop"),
        )

    headers = {**AUTH, "X-Chat-Thinking": "1"}
    if mode != "legacy":
        headers["X-Chat-Summary"] = "1"
    with TestClient(create_app(SETTINGS, httpx.MockTransport(provider))) as client:
        response = client.post(
            BASE + "stream",
            json=request(model="deepseek", question=question, summary="private-history"),
            headers=headers,
        )
        assert "private-" not in response.text + caplog.text
        rows = [json.loads(line) for line in response.iter_lines()]
        assert [r["type"] for r in rows[-2:]] == ["delta", "complete"]
        assert rows[-2]["payload"] == "沿湖走。"
        assert len(calls) == (1 if mode in ("private", "legacy", "no_signal") else 2)
        if len(calls) > 1:
            brief = calls[1]
            assert "tools" not in brief and brief["thinking"] == {"type": "disabled"}
            assert "private-" not in str(brief)
            assert len(brief["messages"]) == 2
            assert json.loads(brief["messages"][-1]["content"]) == {
                "旅行问题": question,
                "刚执行的查询类别": [],
                "上一段说明": "",
            }
        notes = [r["payload"]["summary"] for r in rows[:-2] if "summary" in r["payload"]]
        if mode == "stream":
            full = "考虑到老人同行，优先选择平缓的路线。"
            assert notes == ["考虑到老人同行，", full, full]
        else:
            assert not notes


def test_tool_context_is_limited_to_public_categories_and_verified_time_of_day():
    assert lookup_label("getCurrentTime", '"2030-01-02T20:31:56.999"') == "已核对的时段：夜间"
    assert lookup_label("getCurrentTime", '"2030-01-02T10:30"') == "已核对的时段：上午"
    for bad in ['{"error":"tool_unavailable"}', "secret", '"invalidT18"', "null"]:
        assert lookup_label("getCurrentTime", bad) is None
    assert lookup_label("getCityForecast", "forecast-private") == "天气"
    assert lookup_label("getCurrentUserNickname", "private") is None
    assert lookup_label("prepareHotelBooking", "private") is None


def test_public_brief_streams_before_finish_and_closes_on_cancel():
    async def run():
        arrived = asyncio.Event()
        closed = asyncio.Event()

        class Partial(httpx.AsyncByteStream):
            async def __aiter__(self):
                try:
                    yield frame({"content": "同行有老人，"})
                    await asyncio.sleep(10)
                finally:
                    closed.set()

        def provider(req):
            if "tools" in json.loads(req.content):
                return httpx.Response(200, content=frame({"reasoning_content": "private"}))
            return httpx.Response(200, stream=Partial())

        data = Chat.model_validate(request(model="deepseek", question="杭州全家步行怎么安排？"))
        session = Session(data, thinking=True, summaries=True)

        async def read():
            async with httpx.AsyncClient(transport=httpx.MockTransport(provider)) as client:
                async for line in session.stream(client, SETTINGS):
                    if json.loads(line)["payload"].get("summary") == "同行有老人，":
                        arrived.set()

        task = asyncio.create_task(read())
        await asyncio.wait_for(arrived.wait(), 2)
        assert not closed.is_set()
        session.stop()
        with pytest.raises(asyncio.CancelledError):
            await task
        assert closed.is_set()

    asyncio.run(run())


def test_knowledge_progress_is_opt_in_and_only_for_actual_search():
    from dataclasses import replace

    settings = replace(SETTINGS, knowledge_url="http://index.invalid", knowledge_catalog=CATALOG)
    with TestClient(create_app(settings, httpx.MockTransport(search))) as client:

        def events(question, headers):
            body = request(question=question)
            response = client.post(BASE + "stream", json=body, headers=headers)
            frames = [json.loads(line) for line in response.iter_lines()]
            for seq, item in enumerate(frames, 1):
                assert item["sequence"] == seq
                assert all(item[k] == body[k] for k in ("attempt", "grant", "messageId"))
            return [(f["type"], f["payload"]) for f in frames]

        plain = events(QUESTION, AUTH)
        assert [kind for kind, _ in plain] == ["delta", "complete"]
        headers = {**AUTH, "X-Chat-Progress": "1"}
        assert events(QUESTION, headers) == [
            ("knowledge", "running"),
            ("knowledge", "done"),
            *plain,
        ]
        detailed = {**headers, "X-Chat-Details": "1"}
        hit = {
            "status": "done",
            "attraction": "云舟馆",
            "topic": "建筑特色",
            "source": "合成展馆导览第六页",
        }
        assert events(QUESTION, detailed) == [("knowledge", "running"), ("knowledge", hit), *plain]
        assert events("杭州云舟馆无障碍设施", detailed)[1] == ("knowledge", "empty")
        assert events(QUESTION, {**AUTH, "X-Chat-Details": "1"}) == plain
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
