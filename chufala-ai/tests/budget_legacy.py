"""Run only the archived v2 application with synthetic model transport."""

import json
import sys
from pathlib import Path

import httpx
import uvicorn
from fixtures import SETTINGS

import chufala_ai.main as legacy

folder = Path(sys.argv[2])
assert Path(legacy.__file__).is_relative_to(folder / "old")


async def provider(request):
    assert request.url == "https://api.deepseek.com/chat/completions"
    with (folder / "legacy-calls").open("a") as out:
        out.write("1\n")
    content = json.dumps({"schedules": [{"attractionIds": ["101"]}, {"attractionIds": ["102"]}]})
    return httpx.Response(
        200,
        json={
            "id": "fixture",
            "object": "chat.completion",
            "created": 1,
            "model": SETTINGS.model,
            "choices": [
                {
                    "index": 0,
                    "finish_reason": "stop",
                    "message": {"role": "assistant", "content": content},
                }
            ],
            "usage": {"prompt_tokens": 123, "completion_tokens": 45, "total_tokens": 168},
        },
    )


uvicorn.run(
    legacy.create_app(SETTINGS, httpx.MockTransport(provider)),
    host="127.0.0.1",
    port=int(sys.argv[1]),
    loop="asyncio:SelectorEventLoop",
    access_log=False,
)
