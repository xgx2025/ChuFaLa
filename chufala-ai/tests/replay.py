"""Run the Java entry point against a loopback FastAPI instance and a fake provider."""

import argparse
import asyncio
import json
import os
import shutil
import socket
from collections import Counter
from contextvars import ContextVar
from dataclasses import replace

import httpx
import uvicorn
from chat_fixture import chat_provider, chat_stream, verify_chat
from fastapi import Request
from fixtures import M0, ROOT, SETTINGS, completion
from test_knowledge import CATALOG, search

from chufala_ai.main import create_app

case = ContextVar[str]("case")
calls: Counter[str] = Counter()
steps: dict[str, list[str]] = {}
cancelled = asyncio.Event()
stopped = asyncio.Event()
started = asyncio.Event()
chat_to_cancel: set[str] = set()
chat_stops: set[str] = set()


async def provider(request: httpx.Request):
    if request.url.path == "/v2/vectordb/entities/search":
        assert case.get().startswith("chat:")
        if "石砚园" in case.get():
            raise httpx.ReadTimeout("synthetic")
        if port := os.getenv("CHUFALA_TEST_MILVUS_PORT"):
            async with httpx.AsyncClient(trust_env=False) as local:
                return await local.post(
                    f"http://127.0.0.1:{int(port)}{request.url.path}", json=json.loads(request.content)
                )
        return search(request)
    if (scenario := case.get()).startswith("chat:"):
        return await chat_provider(request, scenario[5:])
    calls[scenario] += 1
    if scenario == "cancel":
        started.set()
        try:
            await asyncio.sleep(20)
        finally:
            cancelled.set()
        raise AssertionError("model did not stop")
    if scenario in ("RecommendHotel", "CalculateBudget"):
        raw = json.loads((M0 / "model.json").read_text(encoding="utf-8"))
        data = json.loads(json.loads(request.content)["messages"][1]["content"])
        assert data["routes"] == [["湖畔步道", "南岸展馆"], ["茶园"], ["运河古街"]]
        if scenario == "RecommendHotel":
            assert data["nights"] == [1, 2]
            output = raw["hotels"]
        else:
            output = raw["budget"]
            for item in output["budgetList"]:
                item["amountCents"] = item.pop("amount") * 100
        return httpx.Response(
            200,
            json={
                "id": "mock",
                "created": 1,
                "object": "chat.completion",
                "model": SETTINGS.model,
                "choices": [
                    {
                        "index": 0,
                        "message": {"role": "assistant", "content": json.dumps(output)},
                        "finish_reason": "stop",
                    }
                ],
                "usage": {"prompt_tokens": 123, "completion_tokens": 45, "total_tokens": 168},
            },
        )
    return await completion(request, "hangzhou" if scenario == "PlanItinerary" else scenario)


knowledge_off = os.getenv("CHUFALA_TEST_KNOWLEDGE_OFF") == "1"
app = create_app(
    replace(
        SETTINGS,
        doubao_key="mock-only",
        knowledge_url="" if knowledge_off else "http://index.invalid",
        knowledge_catalog=CATALOG,
    ),
    httpx.MockTransport(provider),
)


@app.middleware("http")
async def scenario_from_fixture(request: Request, call_next):
    # Only this isolated app uses synthetic IDs and budget markers to inject faults.
    if request.method == "POST":
        body = await request.json()
        if "messageId" in body:
            if request.url.path.endswith("/stop"):
                chat_stops.add(body["grant"])
            if body.get("question") == "停止":
                chat_to_cancel.add(body["grant"])
            if "question" in body:
                assert "userId" not in body and "conversationId" not in body
                case.set("chat:" + body["question"])
                if fake := chat_stream(body):
                    return fake
            return await call_next(request)
        if request.url.path.endswith("/propose"):
            assert "userId" not in body and "image" not in body["route"][0]
            return await call_next(request)
        task = body["taskId"]
        if request.url.path.endswith("/stop"):
            stopped.set()
        elif "stepId" in body:
            step = body["stepId"]
            steps.setdefault(task, []).append(step)
            marker = body["plan"]["budgetCents"]
            case.set("cancel" if marker == 200100 else step)
            if body["plan"]["dayNum"] == 1 and step == "PlanItinerary":
                case.set("one-day")
            if marker == 245000 and step == "PlanItinerary":
                case.set("timed")
            assert "userId" not in body and "image" not in body["state"]["attractions"][0]
            if marker == 200200 and step == "PlanItinerary":
                body["attempt"] = 2
                # Simulate a late response from a different execution.
                from fastapi.responses import JSONResponse

                return JSONResponse(
                    {
                        **{
                            k: body[k]
                            for k in (
                                "taskId",
                                "stepId",
                                "schemaVersion",
                                "workflowVersion",
                                "attempt",
                            )
                        },
                        "nextStep": "WeatherInquiry",
                        "stage": "routes",
                        "state": {},
                        "usage": None,
                    }
                )
        else:
            case.set(task)
    return await call_next(request)


@app.get("/test/started")
async def wait_for_model():
    await asyncio.wait_for(started.wait(), 5)
    return {"ready": True}


async def run(offline: bool, workflow: bool, chat: bool) -> None:
    if (workflow or chat) and not all(
        os.environ.get(k) for k in ("CHUFALA_TEST_MYSQL_PORT", "CHUFALA_TEST_REDIS_PORT")
    ):
        raise RuntimeError("replay requires isolated MySQL and Redis ports")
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
                "-Dtest=ChatReplayIT"
                if chat
                else "-Dtest=WorkflowReplayIT"
                if workflow
                else "-Dtest=SelectionReplayIT",
                "-Dsurefire.failIfNoSpecifiedTests=false",
                "test",
                cwd=ROOT.parent / "chufala-backend",
                env={**os.environ, "CHUFALA_TEST_AI_PORT": str(port)},
            )
            if await process.wait() != 0:
                raise SystemExit("Java replay failed")
            if chat:
                verify_chat(len(chat_to_cancel) == 1 and chat_to_cancel <= chat_stops)
                return
            if workflow:
                assert stopped.is_set() and cancelled.is_set()
                complete = [
                    "FetchCandidates",
                    "PlanItinerary",
                    "WeatherInquiry",
                    "DistanceCalculation",
                    "RecommendHotel",
                    "CalculateBudget",
                ]
                assert sorted(steps.values()) == sorted(
                    [
                        complete,
                        complete,
                        complete,
                        complete,
                        complete,
                        complete,
                        complete[:2],
                        complete[:2] + complete[1:],
                        complete[:2],
                        complete[:2],
                    ]
                ), steps
                assert calls == Counter(
                    {
                        "PlanItinerary": 7,
                        "RecommendHotel": 4,
                        "CalculateBudget": 5,
                        "cancel": 1,
                        "one-day": 2,
                    }
                ), calls
                return
            assert calls == Counter(
                ["hangzhou", "no-tips", "short", "duplicate", "unknown", "format", "timeout"]
            ), calls
        finally:
            server.should_exit = True
            await service


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("-o", "--offline", action="store_true", help="Use the local Maven cache")
    parser.add_argument(
        "--workflow", action="store_true", help="run M2 with disposable MySQL and Redis"
    )
    parser.add_argument(
        "--chat", action="store_true", help="run M3 with disposable MySQL and Redis"
    )
    args = parser.parse_args()
    asyncio.run(run(args.offline, args.workflow, args.chat))
