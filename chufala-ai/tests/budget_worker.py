"""Only used by budget_http.py. Inject faults in real worker processes, never in the API."""

import asyncio
import json
import os
import sys
from dataclasses import replace
from pathlib import Path

import httpx
import uvicorn
from chat_fixture import completion
from fixtures import SETTINGS

from chufala_ai.budget import driver, store
from chufala_ai.main import create_app

port = int(sys.argv[1])
folder = Path(sys.argv[2])
mode = sys.argv[3]
switch = folder / f"fault-{port}"


def fault():
    return switch.read_text(encoding="ascii") if switch.exists() else ""


async def provider(request: httpx.Request):
    body = json.loads(request.content)
    if body.get("stream"):
        return completion("杭州欢迎你")
    assert request.url == "https://api.deepseek.com/chat/completions"
    with (folder / "calls").open("a", encoding="ascii") as file:
        file.write("1\n")
    case = fault()
    if case == "during-call":
        os._exit(37)
    if case == "hang":
        await asyncio.sleep(25)
    if case == "lost":
        raise httpx.ReadError("simulated loss")
    itinerary = {"schedules": [{"attractionIds": ["101"]}, {"attractionIds": ["102"]}]}
    if case == "three-days":
        itinerary["schedules"].append({"attractionIds": ["103"]})
    return httpx.Response(
        200,
        json={
            "id": "fake",
            "created": 1,
            "object": "chat.completion",
            "model": SETTINGS.model,
            "choices": [
                {
                    "index": 0,
                    "finish_reason": "stop",
                    "message": {"role": "assistant", "content": json.dumps(itinerary)},
                }
            ],
            "usage": None
            if case == "no-usage"
            else {"prompt_tokens": 123, "completion_tokens": 45, "total_tokens": 168},
        },
    )


original_finish = store.finish
original_put = driver.AsyncPostgresSaver.aput
original_advance = driver.Driver.advance


async def finish(conn, result):
    if fault() == "before-receipt":
        os._exit(37)
    await original_finish(conn, result)
    if fault() == "after-receipt":
        os._exit(37)


async def put(self, *args, **kwargs):
    result = await original_put(self, *args, **kwargs)
    if fault() == "disconnect":
        # Break the session inside an uncommitted saver write.
        await self.conn.close()
    return result


async def advance(self, req, payload, *, applying):
    result = await original_advance(self, req, payload, applying=applying)
    if applying and fault() == "after-change":
        os._exit(37)
    return result


store.finish = finish
driver.AsyncPostgresSaver.aput = put
driver.Driver.advance = advance
settings = replace(
    SETTINGS,
    budget_graph_enabled=mode != "off",
    budget_graph_dsn=os.environ["AI_BUDGET_GRAPH_DSN"] if mode == "on" else "",
)
uvicorn.run(
    create_app(settings, httpx.MockTransport(provider)),
    host="127.0.0.1",
    port=port,
    loop="asyncio:SelectorEventLoop",
    access_log=False,
    log_level="warning",
)
