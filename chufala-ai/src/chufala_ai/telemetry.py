"""Content-free M7 events. No prompts, credentials, image URLs or tool arguments."""

import json
import logging
import time
from typing import Any
from uuid import uuid4

logger = logging.getLogger("uvicorn.error.m7")


def event(kind: str, flow: str, key: str, attempt: int, **fields: Any) -> None:
    try:
        record = {
            "eventId": uuid4().hex,
            "event": kind,
            "flow": flow,
            "operation": key,
            "attempt": attempt,
            "timestampMs": time.time_ns() // 1_000_000,
            **fields,
        }
        logger.info("m7_event %s", json.dumps(record, separators=(",", ":")))
    except Exception:  # noqa: BLE001
        # Logging must never turn a valid reply into a failure.
        return


class Invocation:
    """One upstream HTTP request. The last usage frame is not necessarily an increment."""

    def __init__(
        self,
        flow: str,
        key: str,
        attempt: int,
        round_no: int,
        provider: str,
        model: str,
        prompt: str,
        *,
        call_id: str | None = None,
    ):
        self.identity = (flow, key, attempt)
        self.fields = {
            "callId": call_id or uuid4().hex,
            "round": round_no,
            "provider": provider,
            "model": model,
            "prompt": prompt,
        }
        self.started = time.monotonic()
        self.input: int | None = None
        self.output: int | None = None
        self.cached: int | None = None
        self.first: int | None = None
        self.reason = "interrupted"
        self.model_match: bool | None = None
        self.observed = False
        self.conflicts: set[str] = set()
        event("model_start", *self.identity, **self.fields)

    def content(self) -> None:
        if self.first is None:
            self.first = int(1000 * (time.monotonic() - self.started))

    def observe(self, usage: object) -> None:
        if not isinstance(usage, dict):
            return

        def count(name: str) -> int | None:
            n = usage.get(name)
            return n if type(n) is int and 0 <= n < 2**63 else None

        cached = count("prompt_cache_hit_tokens")
        details = usage.get("prompt_tokens_details")
        if cached is None and isinstance(details, dict):
            value = details.get("cached_tokens")
            cached = value if type(value) is int and value >= 0 else None
        self.observed = True

        def merge(name: str, before: int | None, after: int | None) -> int | None:
            if before is not None and after is not None and after != before:
                self.conflicts.add(name)
            if name in self.conflicts:
                return None
            return before if after is None else after

        # Repeated totals are not increments. A conflict only invalidates its own field.
        self.input = merge("input", self.input, count("prompt_tokens"))
        self.output = merge("output", self.output, count("completion_tokens"))
        self.cached = merge("cached", self.cached, cached)

    def finish(self) -> None:
        event(
            "model_end",
            *self.identity,
            **self.fields,
            reason=self.reason,
            elapsedMs=int(1000 * (time.monotonic() - self.started)),
            firstMs=self.first,
            inputTokens=self.input,
            outputTokens=self.output,
            cachedTokens=self.cached,
            modelMatch=self.model_match,
            usage="conflict"
            if self.conflicts
            else "complete"
            if None not in (self.input, self.output)
            else "partial"
            if self.observed
            else "missing",
        )
