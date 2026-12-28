"""Canonical inputs for the budget-pilot-2 internal contract."""

import hashlib
import json
from typing import Any

from chufala_ai.api.budget_protocol import (
    BoundRequest,
    BudgetInput,
    GraphRef,
    ResumeRequest,
    StartRequest,
    StepRequest,
)

type Work = StepRequest | StartRequest | ResumeRequest
type Binding = Work | BoundRequest


class Conflict(Exception):
    """The supplied parent or the persisted chain cannot authorize this transition."""


class Uncertain(Exception):
    """Do not retry inference or advance to another operation."""


def ref(req: Binding) -> GraphRef | None:
    return None if isinstance(req, StepRequest) else req.graph


def digest(value: Any) -> str:
    data = json.dumps(
        value, sort_keys=True, separators=(",", ":"), ensure_ascii=False, allow_nan=False
    )
    return hashlib.sha256(data.encode("utf-8")).hexdigest()


def input_digest(req: Work) -> str:
    return digest(
        req.model_dump(
            mode="json",
            exclude={
                "deadlineEpochMs": True,
                "operation": {"inputDigest", "epoch", "operationId"},
            },
        )
    )


def projection(snapshot: BudgetInput) -> dict:
    """A later sampling time alone doesn't change the quoted room, rate or source."""
    data = snapshot.model_dump(mode="json", exclude={"roomPrices": {"__all__": {"sampledAt"}}})
    data["roomPrices"].sort(key=lambda p: (p["hotelId"], p["date"]))
    return data


def evidence(snapshot: BudgetInput) -> str:
    return digest(projection(snapshot))


def marker(req: Binding) -> dict:
    graph = ref(req)
    return {
        "operation": req.operation.model_dump(exclude={"epoch"}),
        "graph": graph.model_dump() if graph else None,
    }
