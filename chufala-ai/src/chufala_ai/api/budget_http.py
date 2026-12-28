"""Opt-in internal protocol. No browser router or runtime database migrations."""

import asyncio
import logging
import time
from collections.abc import Callable
from typing import Annotated

from fastapi import Depends, FastAPI, Header, Request
from fastapi.responses import JSONResponse
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer
from psycopg.errors import UniqueViolation

from chufala_ai.api.budget_protocol import (
    GraphCapabilities,
    InspectRequest,
    ResumeRequest,
    StartRequest,
    StepRequest,
    StopReceipt,
    StopRequest,
)
from chufala_ai.budget import service, store
from chufala_ai.budget.identity import Binding, Conflict, Work, digest, ref
from chufala_ai.core.settings import Settings

MAX_ACTIVE = 8
logger = logging.getLogger("uvicorn.error.budget")


def key(req: Binding) -> str:
    graph = ref(req)
    return digest([req.operation.model_dump(), graph.model_dump() if graph else None])


def install(app: FastAPI, settings: Settings, authorized: Callable) -> None:
    dsn = settings.budget_graph_dsn
    active: dict[str, asyncio.Task] = {}
    base = "/internal/v2"

    def error(status, reason):
        return JSONResponse({"error": reason}, status)

    class Rejected(Exception):
        def __init__(self, status, reason):
            self.status = status
            self.reason = reason

    @app.exception_handler(Rejected)
    async def rejected(_: Request, exc: Rejected):
        return error(exc.status, exc.reason)

    async def authenticate(
        auth: Annotated[HTTPAuthorizationCredentials | None, Depends(HTTPBearer(auto_error=False))],
    ):
        if not authorized(auth):
            raise Rejected(401, "unauthorized")

    async def owner(
        _: Annotated[None, Depends(authenticate)],
        boot: Annotated[str | None, Header(alias="X-AI-Owner")] = None,
    ):
        if boot != app.state.boot:
            raise Rejected(409, "wrong_owner")

    @app.get(base + "/capabilities", include_in_schema=False, dependencies=[Depends(authenticate)])
    async def capabilities():
        return GraphCapabilities(
            workflowVersion="budget-lg-v1",
            schemaVersion=2,
            graphRevision="budget-pilot-2",
            boot=app.state.boot,
            storageReady=await store.ready(dsn),
        )

    async def handle(req: Work | InspectRequest | StopRequest):
        remaining = min(75, req.deadlineEpochMs / 1000 - time.time())
        if remaining <= 0:
            return error(504, "deadline")
        k = key(req)
        if isinstance(req, StopRequest):
            task = active.get(k)
            delivered = task is not None and task.cancel()
            return StopReceipt(
                operation=req.operation,
                graph=req.graph,
                delivery="signalled" if delivered else "not_running",
            )
        if not dsn:
            return error(503, "unavailable")
        try:
            async with asyncio.timeout(remaining):
                if isinstance(req, InspectRequest):
                    return await service.inspect(dsn, req)
                if k in active:
                    return error(409, "in_flight")
                if len(active) >= MAX_ACTIVE:
                    return error(503, "unavailable")
                task = asyncio.create_task(service.execute(dsn, req, app.state.model))
                active[k] = task
                try:
                    return await task
                except asyncio.CancelledError:
                    current = asyncio.current_task()
                    if current and current.cancelling():
                        raise
                    return error(409, "in_flight")
                finally:
                    active.pop(k, None)
        except TimeoutError:
            return error(504, "deadline")
        except BlockingIOError:
            return error(409, "in_flight")
        except (Conflict, UniqueViolation):
            return error(409, "stale_parent")
        except ValueError:
            return error(422, "invalid_request")
        except Exception as exc:  # noqa: BLE001 - never expose DSNs, prompts or saver internals
            logger.warning("budget operation=%s failure=%s", k[:12], type(exc).__name__)
            return error(503, "unavailable")

    # Keep the independent, versioned OpenAPI export as the only graph schema.
    def endpoint(action: str):
        return app.post(
            base + "/plans/" + action, include_in_schema=False, dependencies=[Depends(owner)]
        )

    @endpoint("step")
    async def step(payload: StepRequest):
        return await handle(payload)

    @endpoint("start")
    async def start(payload: StartRequest):
        return await handle(payload)

    @endpoint("resume")
    async def resume(payload: ResumeRequest):
        return await handle(payload)

    @endpoint("inspect")
    async def inspect(payload: InspectRequest):
        return await handle(payload)

    @endpoint("stop")
    async def stop(payload: StopRequest):
        return await handle(payload)
