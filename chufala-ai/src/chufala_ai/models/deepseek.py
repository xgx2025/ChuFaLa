import asyncio

import httpx
from openai import APIError, APITimeoutError, AsyncOpenAI

from chufala_ai.api.contracts import SelectionRequest, Usage
from chufala_ai.core.settings import Settings
from chufala_ai.prompts import attractions_v1
from chufala_ai.telemetry import Invocation


class SelectionFailure(Exception):
    def __init__(self, code: str, status: int = 502):
        self.code = code
        self.status = status


class DeepSeek:
    def __init__(self, settings: Settings, http: httpx.AsyncClient):
        if not settings.ready:
            raise ValueError("selection model unavailable")
        self.model = settings.model
        self.timeout = settings.timeout
        self.client = AsyncOpenAI(
            api_key=settings.model_key,
            base_url="https://api.deepseek.com",
            http_client=http,
            max_retries=0,
            timeout=self.timeout,
        )

    async def generate(
        self, request: SelectionRequest, usage: Usage, attempt: int, *, call_id: str | None = None
    ) -> str:
        call = Invocation(
            "plan",
            request.taskId,
            attempt,
            1,
            "deepseek",
            self.model,
            attractions_v1.VERSION,
            call_id=call_id,
        )
        try:
            content = await self.complete(
                attractions_v1.SYSTEM, request.model_dump_json(exclude={"taskId"}), usage, call
            )
            call.reason = "stop"
            return content
        except SelectionFailure as exc:
            status = getattr(exc.__cause__, "status_code", None)
            call.reason = f"http_{status}" if isinstance(status, int) else exc.code
            raise
        finally:
            call.finish()

    async def complete(self, system: str, data: str, usage: Usage, call: Invocation) -> str:
        try:
            async with asyncio.timeout(self.timeout):
                result = await self.client.chat.completions.create(
                    model=self.model,
                    messages=[
                        {"role": "system", "content": system},
                        {"role": "user", "content": data},
                    ],
                    temperature=0,
                    response_format={"type": "json_object"},
                )
        except (TimeoutError, APITimeoutError) as exc:
            raise SelectionFailure("model_timeout", 504) from exc
        except APIError as exc:
            raise SelectionFailure("provider_error") from exc
        call.model_match = result.model == self.model
        if result.usage:
            call.observe(result.usage.model_dump())
            usage.inputTokens, usage.outputTokens = call.input, call.output
        if result.model != self.model:
            raise SelectionFailure("unexpected_model")
        if not result.choices or result.choices[0].finish_reason != "stop":
            raise SelectionFailure("incomplete_output")
        return result.choices[0].message.content or ""
