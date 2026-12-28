"""No database needed for the digest vectors, graph transitions or default-off check."""

import json
import os
import subprocess
import sys
from copy import deepcopy

from fixtures import M0
from langchain_core.runnables import RunnableConfig
from langgraph.checkpoint.memory import InMemorySaver
from langgraph.types import Command
from langsmith import tracing_context

from chufala_ai.api.budget_protocol import StartRequest
from chufala_ai.budget.identity import digest, evidence, input_digest
from chufala_ai.planning.budget_graph import build, initial


def request():
    samples = json.loads((M0.parent / "budget/contract/internal.json").read_text(encoding="utf8"))
    return StartRequest.model_validate(samples["start"]["body"])


def test_canonical_start_vector():
    req = request()
    legacy = deepcopy(req)
    legacy.operation = legacy.operation.model_copy(update={"graphRevision": "budget-pilot-1"})
    assert (
        input_digest(legacy) == "64cb4b698144b1fbdb02ce13fe53753f844e08c568f808bd3873594b2a8d9d1b"
    )
    expected = "4dbd50b8faf9070ba5b24cbcb987d0da8ed1c28af04efde521cf36182cefe868"
    values = {"😀": ["杭州", 1.0, -0.0, 0.0001, 1e-05, 1e15, 1e16, 1e23, 5e-324], chr(57344): "x"}
    assert digest(values) == "982e4ec627e365f25271da599b9f6a1d7e2716963e1c82ed6009ca48db060736"
    assert input_digest(req) == expected
    req.deadlineEpochMs += 100
    req.operation.epoch += 1
    req.operation.operationId = req.operation.taskId
    assert input_digest(req) == expected
    stable = "ace7d8cd86fab87679f35c22e0ba2d8281915704a672d1ffee4fd78532ca5006"
    assert evidence(req.snapshot) == stable
    req.snapshot.roomPrices[0].sampledAt = "2030-03-31T01:23:45Z"
    assert evidence(req.snapshot) == stable
    assert input_digest(req) != expected
    req.snapshot.roomPrices[0].roomId = "402"
    assert evidence(req.snapshot) != stable


def test_real_interrupt_in_memory():
    req = request()
    with tracing_context(enabled=False):
        graph = build(InMemorySaver())
        config: RunnableConfig = {"configurable": {"thread_id": req.graph.threadId}}
        first = graph.invoke(initial(req), config)
        card = first["__interrupt__"][0]
        assert card.value["draft"]["estimate"]["totalCents"] == 111000
        assert graph.get_state(config).next == ("wait",)
        reply = {
            "binding": first["binding"],
            "interaction": "synthetic",
            "change": card.value["options"][1]["change"],
        }
        end = graph.invoke(Command(resume=reply), config)
        assert end["snapshot"]["starts"] == [[600], [540]]
        assert end["outcome"]["draft"]["estimate"]["totalCents"] == 97000
        assert not graph.get_state(config).next


def test_evidence_is_sorted_only_for_nightly_prices():
    req = request()
    before = input_digest(req)
    proof = evidence(req.snapshot)
    req.snapshot.roomPrices.reverse()
    assert evidence(req.snapshot) == proof
    assert input_digest(req) != before
    req.snapshot.roomPrices[0].source = "复核来源"
    assert evidence(req.snapshot) != proof
    req = request()
    req.snapshot.state.attractions.reverse()
    assert evidence(req.snapshot) != proof
    assert input_digest(req) != before
    req = request()
    req.snapshot.state.queriedAt = None
    assert evidence(req.snapshot) != proof


def test_disabled_service_does_not_import_graph_or_connect():
    env = {k: v for k, v in os.environ.items() if not k.startswith(("AI_", "DEEPSEEK", "DOUBAO"))}
    env["AI_BUDGET_GRAPH_DSN"] = "invalid-never-used"
    subprocess.run(
        [
            sys.executable,
            "-c",
            """
import sys
from chufala_ai.main import app
assert not {"langgraph","psycopg"}.intersection(sys.modules)
assert not any(route.path.startswith("/internal/v2/") for route in app.routes)
""",
        ],
        env=env,
        check=True,
    )
