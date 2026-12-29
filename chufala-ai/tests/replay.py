"""Run Java against loopback FastAPI with fixtures or an explicitly selected live service."""

import argparse
import asyncio
import json
import os
import shutil
import socket
from collections import Counter
from contextvars import ContextVar
from dataclasses import replace
from pathlib import Path
from tempfile import TemporaryDirectory

import httpx
import uvicorn
from chat_fixture import chat_provider, chat_stream, verify_chat
from fastapi import Request
from fixtures import ROOT, SETTINGS, completion
from test_knowledge import CATALOG, search
from verify_knowledge import SearchOnly, configuration, write_cases

from chufala_ai.main import create_app

FAULTS = ["no-tips", "short", "duplicate", "unknown", "format", "timeout", "numeric-id"]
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
                    f"http://127.0.0.1:{int(port)}{request.url.path}",
                    json=json.loads(request.content),
                )
        return search(request)
    if (scenario := case.get()).startswith("chat:"):
        if scenario == "chat:owner-probe":
            from chat_fixture import completion as answer
            from chat_fixture import tool

            if json.loads(request.content)["messages"][-1]["role"] == "tool":
                return answer("received")
            return tool("lookup", {})
        return await chat_provider(request, scenario[5:])
    calls[scenario] += 1
    if scenario == "cancel":
        started.set()
        try:
            await asyncio.sleep(20)
        finally:
            cancelled.set()
        raise AssertionError("model did not stop")
    budget = 210000 + FAULTS.index(scenario) * 100 if scenario in FAULTS else None
    return await completion(
        request, "hangzhou" if scenario == "PlanItinerary" else scenario, budget
    )


knowledge_off = os.getenv("CHUFALA_TEST_KNOWLEDGE_OFF") == "1"
app = create_app(
    replace(
        SETTINGS,
        doubao_key="mock-only",
        require_owner=os.getenv("CHUFALA_TEST_REQUIRE_OWNER") == "1",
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
            if request.url.path.endswith("/result") and body.get("toolCallId") == "stub":
                from fastapi.responses import JSONResponse

                return JSONResponse({"status": "accepted"})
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
            assert body["workflowVersion"] == "python-v2"
            case.set("cancel" if marker == 200100 else step)
            if body["plan"]["dayNum"] == 1 and step == "PlanItinerary":
                case.set("one-day")
            if 210000 <= marker <= 210600 and step == "PlanItinerary":
                case.set(FAULTS[marker // 100 - 2100])
            if marker == 245000 and step == "PlanItinerary":
                case.set("timed")
            if marker == 100000 and step == "PlanItinerary":
                case.set("budget")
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
    return await call_next(request)


@app.get("/test/started")
async def wait_for_model():
    await asyncio.wait_for(started.wait(), 5)
    if os.getenv("CHUFALA_TEST_REQUIRE_OWNER") == "1":
        started.clear()
    return {"ready": True}


class DeepSeekOnly(httpx.AsyncHTTPTransport):
    """Keep the paid smoke test limited to one synthetic conversation."""

    remaining = 6

    async def handle_async_request(self, request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content)
        if (
            str(request.url) != "https://api.deepseek.com/v1/chat/completions"
            or body.get("model") != "deepseek-flash"
            or self.remaining <= 0
        ):
            raise RuntimeError("unexpected provider request")
        self.remaining -= 1
        body.setdefault("max_tokens", 1200)
        return await super().handle_async_request(
            httpx.Request(
                "POST",
                request.url,
                headers={"Authorization": request.headers["Authorization"]},
                json=body,
                extensions=request.extensions,
            )
        )


async def run(
    offline: bool,
    workflow: bool,
    chat: bool,
    local_qwen: bool = False,
    knowledge: bool = False,
    deepseek: bool = False,
) -> None:
    if not all(os.environ.get(k) for k in ("CHUFALA_TEST_MYSQL_PORT", "CHUFALA_TEST_REDIS_PORT")):
        raise RuntimeError("replay requires isolated MySQL and Redis ports")
    mvn = shutil.which("mvn")
    if not mvn:
        raise RuntimeError("Maven required")
    with socket.socket() as listener, TemporaryDirectory() as directory:
        listener.bind(("127.0.0.1", 0))
        port = listener.getsockname()[1]
        # The live smoke path cannot read cloud keys or use a remote model address.
        target = create_app(replace(SETTINGS, model_key="", doubao_key="")) if local_qwen else app
        suite = "ChatReplayIT" if chat else "WorkflowReplayIT"
        java_env = {
            k: v
            for k, v in os.environ.items()
            if not k.startswith(("AI_", "DEEPSEEK_", "DOUBAO_", "CHUFALA_TEST_REVIEWED_CASES"))
        }
        java_env.pop("CHUFALA_TEST_DEEPSEEK_PREVIEW", None)
        if deepseek:
            key = os.environ.get("DEEPSEEK_API_KEY", "").strip()
            if not key:
                raise RuntimeError("--deepseek requires DEEPSEEK_API_KEY")
            target = create_app(replace(SETTINGS, model_key=key), DeepSeekOnly(trust_env=False))
            suite = "ChatReplayIT#deepSeekPreview"
            java_env["CHUFALA_TEST_DEEPSEEK_PREVIEW"] = "1"
        if knowledge:
            settings = configuration()
            target = create_app(settings, SearchOnly(settings.knowledge_url))
            cases = Path(directory) / "reviewed.json"
            write_cases(settings, cases)
            java_env["CHUFALA_TEST_REVIEWED_CASES"] = str(cases)
            suite = "ChatReplayIT#reviewedKnowledge"
        if local_qwen:
            suite = "ChatReplayIT#localTravelAnswer+weatherWithAndWithoutLocation"
        server = uvicorn.Server(uvicorn.Config(target, access_log=False))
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
                f"-Dtest={suite}",
                "-Dsurefire.failIfNoSpecifiedTests=false",
                "test",
                cwd=ROOT.parent / "chufala-backend",
                env={
                    **java_env,
                    "CHUFALA_TEST_AI_PORT": str(port),
                    "CHUFALA_LOCAL_QWEN": "1" if local_qwen else "0",
                },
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
                        *[complete] * 9,
                        complete[:2],
                        complete[:2] + complete[1:],
                        complete[:2],
                        complete[:2],
                        complete,
                        *[complete[:2] for _ in FAULTS[1:]],
                    ]
                ), steps
                expected = Counter({"PlanItinerary": 9, "cancel": 1, "one-day": 2, "budget": 1})
                expected.update(FAULTS)
                assert calls == expected, calls
        finally:
            server.should_exit = True
            await service


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("-o", "--offline", action="store_true", help="Use the local Maven cache")
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument(
        "--workflow", action="store_true", help="run planning with disposable MySQL and Redis"
    )
    mode.add_argument(
        "--chat", action="store_true", help="run chat with disposable MySQL and Redis"
    )
    mode.add_argument("--local-qwen", action="store_true", help="real loopback Qwen, synthetic DB")
    mode.add_argument(
        "--deepseek", action="store_true", help="paid DeepSeek smoke test, synthetic DB"
    )
    mode.add_argument(
        "--knowledge", action="store_true", help="read-only Milvus, disposable MySQL and Redis"
    )
    args = parser.parse_args()
    asyncio.run(
        run(args.offline, args.workflow, args.chat, args.local_qwen, args.knowledge, args.deepseek)
    )
