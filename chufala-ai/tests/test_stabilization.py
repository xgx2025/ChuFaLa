"""M7 regression cases using only synthetic upstream responses."""

import asyncio
import json

import httpx
import pytest
from fixtures import SETTINGS
from test_chat import chunk, request
from test_knowledge import DAY, GUIDE, MISSING, search

from chufala_ai.api.chat import Chat
from chufala_ai.assistant.chat import Session

TOOL = {"name": "lookup", "description": "test", "parameters": {}}


def play(responses: list[httpx.Response]):
    async def run():
        chat = Chat.model_validate(request(tools=[TOOL]))
        session = Session(chat)
        queue = iter(responses)
        events = []
        async with httpx.AsyncClient(transport=httpx.MockTransport(lambda _: next(queue))) as http:
            async for line in session.stream(http, SETTINGS):
                event = json.loads(line)
                events.append(event["type"])
                if event["type"] == "toolCall":
                    call = event["payload"]["toolCallId"]
                    session.pending[call].set_result('{"error":"tool_unavailable"}')
        assert not session.pending
        return events

    return asyncio.run(run())


def invoke(index: int):
    return chunk(
        {
            "content": "我查一下",
            "tool_calls": [
                {"index": 0, "id": f"id{index}", "function": {"name": "lookup", "arguments": "{}"}}
            ],
        },
        "tool_calls",
    )


@pytest.mark.parametrize("count", [1, 2, 7])
@pytest.mark.parametrize("body", ["", " \n", "目前无法核实"])
def test_final_round_needs_its_own_answer(count, body):
    responses = [invoke(i) for i in range(count)] + [chunk({"content": body}, "stop")]
    events = play(responses)
    assert events.count("toolCall") == count
    assert events[-1] == ("complete" if body.strip() else "failed")


def test_whitespace_is_not_an_answer():
    assert play([chunk({"content": "  \n"}, "stop")]) == ["delta", "failed"]


@pytest.mark.parametrize("bad", [None, -1, "n/a", 1.5, True])
def test_partial_usage_does_not_break_a_valid_answer(bad):
    usage = {"prompt_tokens": bad, "completion_tokens": 7}
    extra = "data: " + json.dumps({"choices": [], "usage": usage}) + "\n\n"
    response = httpx.Response(200, text=chunk({"content": "对"}, "stop").text + extra)
    assert play([response]) == ["delta", "complete"]


def test_knowledge_routing_before_search():
    async def run():
        async with httpx.AsyncClient(transport=httpx.MockTransport(search)) as http:
            for q in (
                "杭州云舟馆的建筑有什么特色？",
                "你能讲讲杭州云舟馆的建筑特色吗？",
                "查资料 杭州云舟馆的建筑有什么特色？",
                "杭州的云舟馆建筑特色",
                "杭州云舟馆有哪些建筑特色",
            ):
                assert "编号 6" in (await GUIDE.answer(http, q, DAY) or ""), q
            assert await GUIDE.answer(http, "云舟馆的建筑有什么特色？", DAY) == MISSING
            assert await GUIDE.answer(http, "杭州云舟馆建筑特色和今天的票价", DAY) is None

    asyncio.run(run())
