import asyncio
import logging
import secrets
import time
from contextlib import asynccontextmanager
from typing import Annotated

import httpx
from fastapi import Depends, FastAPI, Header, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse, StreamingResponse
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer

from chufala_ai.api.advance import Advance, Advanced, Execution
from chufala_ai.api.chat import Chat, ChatExecution, Event, ToolResult
from chufala_ai.api.contracts import ErrorResponse, Usage
from chufala_ai.assistant.chat import Session
from chufala_ai.core.settings import Settings
from chufala_ai.knowledge.guide import Guide
from chufala_ai.models.deepseek import DeepSeek, SelectionFailure
from chufala_ai.planning.proposal import Change, Proposal, propose
from chufala_ai.planning.workflow import advance
from chufala_ai.prompts import attractions_v1
from chufala_ai.telemetry import event

logger = logging.getLogger("uvicorn.error.selection")


class ChatStreamResponse(StreamingResponse):
    media_type = "application/x-ndjson"


def create_app(settings: Settings, transport: httpx.AsyncBaseTransport | None = None) -> FastAPI:
    @asynccontextmanager
    async def lifespan(app: FastAPI):
        app.state.boot = secrets.token_hex(16)
        async with httpx.AsyncClient(transport=transport, trust_env=False) as http:
            app.state.http = http
            app.state.guide = Guide.load(
                settings.knowledge_url, settings.knowledge_catalog, settings.knowledge_token
            )
            app.state.model = DeepSeek(settings, http) if settings.ready else None
            yield

    app = FastAPI(title="ChuFaLa AI", version="1.0.0", lifespan=lifespan)

    @app.exception_handler(RequestValidationError)
    async def invalid_input(_: Request, __: RequestValidationError):
        return JSONResponse({"error": "invalid_request"}, 422)

    @app.get("/live")
    async def live():
        return {"status": "alive"}

    @app.get("/ready", responses={503: {"model": ErrorResponse}})
    async def ready():
        if app.state.model is None:
            return JSONResponse({"error": "not_configured"}, 503)
        return {"status": "ready"}

    # All requests for one execution must reach the same event loop. This is a
    # cancellation signal only, never an authority for task status or recovery.
    active: dict[tuple[str, int], asyncio.Task[Advanced]] = {}
    stopped: dict[tuple[str, int], float] = {}

    def authorized(auth: HTTPAuthorizationCredentials | None) -> bool:
        return bool(
            settings.service_token
            and auth
            and secrets.compare_digest(auth.credentials.encode(), settings.service_token.encode())
        )

    def wrong_owner(owner: str | None) -> bool:
        return settings.require_owner if owner is None else owner != app.state.boot

    @app.get("/internal/v1/capabilities")
    async def capabilities(
        auth: Annotated[HTTPAuthorizationCredentials | None, Depends(HTTPBearer(auto_error=False))],
    ):
        if not authorized(auth):
            return JSONResponse({"error": "unauthorized"}, 401)
        available = ["qwen", "propose"]
        if settings.ready:
            available.extend(["deepseek", "plan"])
        if settings.doubao_key:
            available.append("doubao")
        return {
            "protocol": 1,
            "boot": app.state.boot,
            "available": available,
            "requireOwner": settings.require_owner,
        }

    @app.post("/internal/v1/plans/propose", response_model=Proposal)
    async def propose_change(
        payload: Change,
        auth: Annotated[HTTPAuthorizationCredentials | None, Depends(HTTPBearer(auto_error=False))],
        owner: Annotated[str | None, Header(alias="X-AI-Owner")] = None,
    ):
        if not authorized(auth):
            return JSONResponse({"error": "unauthorized"}, 401)
        if wrong_owner(owner):
            return JSONResponse({"error": "wrong_owner"}, 409)
        return propose(payload)

    @app.post("/internal/v1/plans/stop")
    async def stop(
        payload: Execution,
        auth: Annotated[HTTPAuthorizationCredentials | None, Depends(HTTPBearer(auto_error=False))],
        owner: Annotated[str | None, Header(alias="X-AI-Owner")] = None,
    ):
        if not authorized(auth) or not settings.ready:
            return JSONResponse({"error": "unauthorized"}, 401)
        if wrong_owner(owner):
            return JSONResponse({"error": "wrong_owner"}, 409)
        key = (payload.taskId, payload.attempt)
        # A stop may overtake the corresponding advance request.
        if key not in stopped:
            stopped[key] = time.monotonic()
            asyncio.get_running_loop().call_later(310, stopped.pop, key, None)
        if task := active.get(key):
            task.cancel()
        return {"status": "stopped", "delivery": "signalled" if task else "registered"}

    @app.post(
        "/internal/v1/plans/advance",
        response_model=Advanced,
        responses={status: {"model": ErrorResponse} for status in (401, 409, 422, 502, 503, 504)},
    )
    async def run_step(
        payload: Advance,
        auth: Annotated[HTTPAuthorizationCredentials | None, Depends(HTTPBearer(auto_error=False))],
        owner: Annotated[str | None, Header(alias="X-AI-Owner")] = None,
    ):
        if app.state.model is None:
            return JSONResponse({"error": "not_configured"}, 503)
        if not authorized(auth):
            return JSONResponse({"error": "unauthorized"}, 401)
        if wrong_owner(owner):
            return JSONResponse({"error": "wrong_owner"}, 409)
        key = (payload.taskId, payload.attempt)
        if key in stopped or key in active:
            return JSONResponse({"error": "stopped" if key in stopped else "in_flight"}, 409)
        started = time.monotonic()
        usage = Usage(inputTokens=None, outputTokens=None)
        failure = "none"
        task = asyncio.create_task(advance(payload, app.state.model, usage))
        active[key] = task
        try:
            return await task
        except asyncio.CancelledError:
            failure = "cancelled"
            if key not in stopped:
                raise
            return JSONResponse({"error": failure}, 409)
        except SelectionFailure as exc:
            failure = exc.code
            return JSONResponse({"error": failure}, exc.status)
        except (ValueError, TypeError, AttributeError, httpx.HTTPError):
            failure = "invalid_provider_response"
            return JSONResponse({"error": failure}, 502)
        finally:
            active.pop(key, None)
            event(
                "node_end",
                "plan",
                payload.taskId,
                payload.attempt,
                step=payload.stepId,
                reason=failure,
                elapsedMs=int((time.monotonic() - started) * 1000),
            )
            prompt = attractions_v1.VERSION if payload.stepId == "PlanItinerary" else "none"
            logger.info(
                "taskId=%s attempt=%d step=%s elapsedMs=%d model=%s promptVersion=%s "
                "inputTokens=%s outputTokens=%s failure=%s",
                *key,
                payload.stepId,
                (time.monotonic() - started) * 1000,
                settings.model,
                prompt,
                usage.inputTokens,
                usage.outputTokens,
                failure,
            )

    chats: dict[tuple[str, int, str], Session] = {}
    closed: set[tuple[str, int, str]] = set()

    def end(key: tuple[str, int, str]):
        if key not in closed:
            closed.add(key)
            asyncio.get_running_loop().call_later(310, closed.discard, key)

    @app.post(
        "/internal/v1/chat/stream",
        response_class=ChatStreamResponse,
        responses={
            200: {
                "model": Event,
                "description": "One event per NDJSON line",
                "content": {"application/x-ndjson": {"schema": {"type": "object"}}},
            }
        },
    )
    async def chat_stream(
        payload: Chat,
        auth: Annotated[HTTPAuthorizationCredentials | None, Depends(HTTPBearer(auto_error=False))],
        owner: Annotated[str | None, Header(alias="X-AI-Owner")] = None,
        progress: Annotated[str | None, Header(alias="X-Chat-Progress")] = None,
        thinking: Annotated[str | None, Header(alias="X-Chat-Thinking")] = None,
        summaries: Annotated[str | None, Header(alias="X-Chat-Summary")] = None,
        details: Annotated[str | None, Header(alias="X-Chat-Details")] = None,
    ):
        if not authorized(auth):
            return JSONResponse({"error": "unauthorized"}, 401)
        if wrong_owner(owner):
            return JSONResponse({"error": "wrong_owner"}, 409)
        key = (payload.messageId, payload.attempt, payload.grant)
        if key in chats or key in closed or payload.deadlineMs <= time.time() * 1000:
            return JSONResponse({"error": "inactive"}, 409)
        try:
            settings.chat_provider(payload.model)
        except ValueError:
            return JSONResponse({"error": "not_configured"}, 503)
        session = chats[key] = Session(
            payload,
            app.state.guide,
            progress=progress == "1",
            thinking=thinking == "1",
            summaries=summaries == "1",
            details=details == "1",
        )

        async def lines():
            try:
                async for line in session.stream(app.state.http, settings):
                    yield line
            finally:
                chats.pop(key, None)
                end(key)

        return ChatStreamResponse(lines())

    @app.post("/internal/v1/chat/result")
    async def chat_result(
        payload: ToolResult,
        auth: Annotated[HTTPAuthorizationCredentials | None, Depends(HTTPBearer(auto_error=False))],
        owner: Annotated[str | None, Header(alias="X-AI-Owner")] = None,
    ):
        if not authorized(auth):
            return JSONResponse({"error": "unauthorized"}, 401)
        if wrong_owner(owner):
            return JSONResponse({"error": "wrong_owner"}, 409)
        session = chats.get((payload.messageId, payload.attempt, payload.grant))
        future = (
            session.pending.get(payload.toolCallId) if session and not session.stopped else None
        )
        if not future or future.done():
            return JSONResponse({"error": "inactive"}, 409)
        future.set_result(payload.result)
        return {"status": "accepted"}

    @app.post("/internal/v1/chat/stop")
    async def stop_chat(
        payload: ChatExecution,
        auth: Annotated[HTTPAuthorizationCredentials | None, Depends(HTTPBearer(auto_error=False))],
        owner: Annotated[str | None, Header(alias="X-AI-Owner")] = None,
    ):
        if not authorized(auth):
            return JSONResponse({"error": "unauthorized"}, 401)
        if wrong_owner(owner):
            return JSONResponse({"error": "wrong_owner"}, 409)
        key = (payload.messageId, payload.attempt, payload.grant)
        delivery = "closed" if key in closed else "registered"
        end(key)
        if session := chats.get(key):
            session.stop()
            delivery = "signalled"
        return {"status": "stopped", "delivery": delivery}

    if settings.budget_graph_enabled:
        from chufala_ai.api.budget_http import install

        install(app, settings, authorized)

    return app


app = create_app(Settings.from_env())
