import asyncio
import logging
import secrets
import time
from contextlib import asynccontextmanager
from typing import Annotated

import httpx
from fastapi import Depends, FastAPI, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer

from chufala_ai.api.contracts import ErrorResponse, SelectionRequest, SelectionResponse, Usage
from chufala_ai.core.settings import Settings
from chufala_ai.models.deepseek import DeepSeek, SelectionFailure
from chufala_ai.planning.selection import select_attractions
from chufala_ai.prompts import attractions_v1

logger = logging.getLogger("uvicorn.error.selection")


def create_app(settings: Settings, transport: httpx.AsyncBaseTransport | None = None) -> FastAPI:
    @asynccontextmanager
    async def lifespan(app: FastAPI):
        async with httpx.AsyncClient(transport=transport, trust_env=False) as http:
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

    @app.post(
        "/internal/v1/plans/select-attractions",
        response_model=SelectionResponse,
        responses={status: {"model": ErrorResponse} for status in (401, 422, 502, 503, 504)},
    )
    async def select(
        payload: SelectionRequest,
        auth: Annotated[HTTPAuthorizationCredentials | None, Depends(HTTPBearer(auto_error=False))],
    ):
        if app.state.model is None:
            return JSONResponse({"error": "not_configured"}, 503)
        if not auth or not secrets.compare_digest(
            auth.credentials.encode(), settings.service_token.encode()
        ):
            return JSONResponse({"error": "unauthorized"}, 401)
        started = time.monotonic()
        usage = Usage(inputTokens=None, outputTokens=None)
        failure = "none"
        try:
            return await select_attractions(payload, app.state.model, usage)
        except SelectionFailure as exc:
            failure = exc.code
            return JSONResponse({"error": failure}, exc.status)
        except asyncio.CancelledError:
            failure = "cancelled"
            raise
        except (ValueError, TypeError, AttributeError, httpx.HTTPError):
            # SDK exceptions can contain request headers or raw model output.
            failure = "invalid_provider_response"
            return JSONResponse({"error": failure}, 502)
        finally:
            logger.info(
                "taskId=%s elapsedMs=%d model=%s promptVersion=%s inputTokens=%s "
                "outputTokens=%s failure=%s",
                payload.taskId,
                (time.monotonic() - started) * 1000,
                settings.model,
                attractions_v1.VERSION,
                usage.inputTokens,
                usage.outputTokens,
                failure,
            )

    return app


app = create_app(Settings.from_env())
