"""Run the Java entry point against a loopback FastAPI instance and a fake provider."""

import argparse
import asyncio
import os
import shutil
import socket
from collections import Counter
from contextvars import ContextVar

import httpx
import uvicorn
from fastapi import Request
from fixtures import ROOT, SETTINGS, completion

from chufala_ai.main import create_app

case = ContextVar[str]("case")
calls: Counter[str] = Counter()


async def provider(request: httpx.Request):
    scenario = case.get()
    calls[scenario] += 1
    return await completion(request, scenario)


app = create_app(SETTINGS, httpx.MockTransport(provider))


@app.middleware("http")
async def scenario_from_fixture(request: Request, call_next):
    # Only this test app uses the synthetic task ID to choose the simulated response.
    if request.method == "POST":
        case.set((await request.json())["taskId"])
    return await call_next(request)


async def run(offline: bool) -> None:
    mvn = shutil.which("mvn")
    if not mvn:
        raise RuntimeError("Maven required")
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        port = listener.getsockname()[1]
        server = uvicorn.Server(uvicorn.Config(app, access_log=False))
        service = asyncio.create_task(server.serve(sockets=[listener]))
        try:
            while not server.started:
                if service.done():
                    raise RuntimeError("test server failed to start")
                await asyncio.sleep(0.05)
            process = await asyncio.create_subprocess_exec(
                mvn,
                "-B",
                "--no-transfer-progress",
                *(["-o"] if offline else []),
                "-Dtest=SelectionReplayIT",
                "-Dsurefire.failIfNoSpecifiedTests=false",
                "test",
                cwd=ROOT.parent / "chufala-backend",
                env={**os.environ, "CHUFALA_TEST_AI_PORT": str(port)},
            )
            if await process.wait() != 0:
                raise SystemExit("Java replay failed")
            assert calls == Counter(
                ["hangzhou", "no-tips", "short", "duplicate", "unknown", "format", "timeout"]
            ), calls
        finally:
            server.should_exit = True
            await service


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("-o", "--offline", action="store_true", help="Use the local Maven cache")
    asyncio.run(run(parser.parse_args().offline))
