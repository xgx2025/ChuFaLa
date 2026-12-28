"""Deterministic synthetic inputs. Block accidental outbound HTTP during comparisons."""

import json
import os
from contextlib import contextmanager
from pathlib import Path
from unittest.mock import patch

from chufala_ai.api.advance import Advance

from budget_graph import Decision, State

FIXTURE = (
    Path(__file__).resolve().parents[3]
    / "chufala-backend/chufala-web/src/test/resources/budget/hangzhou.json"
)


def snapshot(task_id: str, limit: int = 100000, missing: bool = False) -> Advance:
    case = json.loads(FIXTURE.read_text(encoding="utf-8"))
    case["plan"]["budgetCents"] = limit
    if missing:
        case["state"]["hotels"][0]["priceCents"] = None
    return Advance.model_validate(
        {
            "taskId": task_id,
            "workflowVersion": "python-v2",
            "schemaVersion": 1,
            "attempt": 1,
            "stepId": "CalculateBudget",
            "deadlineEpochMs": 1,
            "plan": case["plan"],
            "state": case["state"],
        }
    )


def answer(state: State, action: str) -> Decision:
    task = state["snapshot"]["taskId"]
    version = state["version"]
    return Decision.model_validate(
        {
            "request_id": f"reply-{task}-{version}",
            "interaction_id": f"{task}:{version}",
            "base_version": version,
            "action": action,
        }
    )


@contextmanager
def offline():
    with (
        patch.dict(os.environ, {"LANGSMITH_TRACING": "false", "LANGCHAIN_TRACING_V2": "false"}),
        patch("httpx.AsyncClient.send", side_effect=AssertionError("unexpected async HTTP")),
        patch("httpx.Client.send", side_effect=AssertionError("unexpected HTTP")),
        patch(
            "chufala_ai.models.deepseek.DeepSeek.generate", side_effect=AssertionError()
        ) as model,
    ):
        yield
        model.assert_not_called()
