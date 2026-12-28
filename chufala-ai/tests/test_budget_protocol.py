"""Same synthetic documents as the Java and browser contract checks."""

import json
from copy import deepcopy

import httpx
import pytest
from fastapi.openapi.models import OpenAPI
from fastapi.testclient import TestClient
from fixtures import M0, ROOT, SETTINGS, budget_sample
from pydantic import ValidationError

from chufala_ai.api import budget_protocol as internal
from chufala_ai.api import interactive as browser
from chufala_ai.api.export import documents
from chufala_ai.main import create_app


def load(name):
    return json.loads((M0.parent / f"budget/contract/{name}.json").read_text(encoding="utf-8"))


PUBLIC, INTERNAL = load("public"), load("internal")
SAMPLES = {**PUBLIC, **INTERNAL}


def parse(name, body):
    module = browser if name in PUBLIC else internal
    return getattr(module, SAMPLES[name]["model"]).model_validate(body)


@pytest.mark.parametrize("name", SAMPLES)
def test_parse(name):
    body = SAMPLES[name]["body"]
    assert parse(name, body).model_dump(mode="json", exclude_unset=True) == body


@pytest.mark.parametrize("case", load("invalid"), ids=lambda c: c["sample"] + "." + c["path"])
def test_reject(case):
    name = case["sample"]
    body = deepcopy(SAMPLES[name]["body"])
    parent = body
    *keys, key = case["path"].split(".")
    for part in keys:
        parent = parent[int(part) if isinstance(parent, list) else part]
    if "value" in case:
        parent[int(key) if isinstance(parent, list) else key] = case["value"]
    else:
        del parent[key]
    with pytest.raises(ValidationError):
        parse(name, body)


@pytest.mark.parametrize("case", load("conflicts"))
def test_conflict_contract(case):
    # Valid wire requests. Authorization and the transaction remain Java responsibilities.
    name = case["sample"]
    request = parse(name, SAMPLES[name]["body"])
    ctx = case["context"]
    if name == "decide":
        error = browser.PlanError.model_validate(case["expected"])
        wait = PUBLIC["waiting"]["body"]["data"]
        if "principal" in ctx:
            assert ctx["principal"] != ctx["owner"]
            assert error.code == 404 and error.data.status is None
        elif "now" in ctx:
            assert ctx["now"] >= wait["expiresAt"] and error.code == 410
        elif "previous" in ctx:
            previous = browser.Decision.model_validate(ctx["previous"])
            assert previous.requestId == request.requestId and previous != request
            assert error.data.reason == "request_conflict"
        else:
            assert error.code == 409
        return
    reason = internal.InternalError.model_validate(case["expected"]).error
    if "checkpointId" in ctx:
        assert ctx["checkpointId"] != request.graph.expectedCheckpointId
        assert reason == "stale_parent"
    elif "boot" in ctx:
        assert ctx["boot"] != INTERNAL["graphCapabilities"]["body"]["boot"]
        assert reason == "wrong_owner"
    else:
        assert ctx["inFlight"] and reason == "in_flight"


def test_synthetic_projections_and_receipts():
    hz = budget_sample()
    start = INTERNAL["start"]["body"]
    assert start["snapshot"]["plan"] == hz["plan"]
    assert start["snapshot"]["state"] == hz["state"]
    interrupted = INTERNAL["interrupt"]["body"]
    waiting = PUBLIC["waiting"]["body"]["data"]
    assert interrupted["operation"] == start["operation"]
    assert interrupted["graph"] == start["graph"]
    assert interrupted["outcome"]["draft"]["estimate"] == waiting["estimate"]
    assert waiting["estimate"]["totalCents"] == hz["expected"]["original"]["totalCents"]
    for public, preview in zip(waiting["options"], interrupted["outcome"]["options"], strict=True):
        assert public["change"] == preview["change"]
        assert (
            public["estimatedCents"] == hz["expected"][public["change"]["direction"]]["totalCents"]
        )
    choice = INTERNAL["resume"]["body"]
    assert choice["graph"]["expectedCheckpointId"] == interrupted["checkpointId"]
    assert (
        choice["command"]["previewDigest"] == interrupted["outcome"]["options"][1]["previewDigest"]
    )
    assert choice["command"]["interactionId"] == PUBLIC["decide"]["body"]["interactionId"]
    assert PUBLIC["decide"]["body"]["optionId"] == waiting["options"][1]["optionId"]
    ready = INTERNAL["ready"]["body"]
    assert ready == INTERNAL["inspected"]["body"]["result"]
    assert ready["operation"] == choice["operation"] and ready["graph"] == choice["graph"]
    assert ready["outcome"]["draft"]["delta"] == waiting["options"][1]["change"]
    assert ready["outcome"]["draft"]["estimate"]["totalCents"] == 97000


@pytest.mark.parametrize("reason", ["missing", "limit", "no_savings"])
def test_explicit_acceptance_keeps_draft(reason):
    result = deepcopy(INTERNAL["interrupt"]["body"])
    outcome = result["outcome"]
    outcome.update(reason=reason, options=[{"change": None, "previewDigest": "b" * 64}])
    draft = outcome["draft"]
    if reason == "limit":
        draft.update(
            draftVersion=3,
            revisionCount=2,
            delta=INTERNAL["ready"]["body"]["outcome"]["draft"]["delta"],
        )
        result["graph"].update(baseDraftVersion=2, expectedCheckpointId="parent")
    if reason == "missing":
        draft["estimate"].update(limitCents=120000, overBudgetCents=0, missing=["第1晚房价"])
    internal.OperationResult.model_validate(result)
    result["graph"].update(
        expectedCheckpointId=result["checkpointId"], baseDraftVersion=draft["draftVersion"]
    )
    draft["delta"] = None
    result.update(
        checkpointId="accepted",
        outcome={
            "type": "READY_TO_SAVE",
            "reason": "accepted",
            "draft": draft,
        },
    )
    internal.OperationResult.model_validate(result)
    draft["draftVersion"] += 1
    with pytest.raises(ValidationError):
        internal.OperationResult.model_validate(result)


def test_separate_documents_and_no_live_routes():
    schemas = documents()
    for name, doc in schemas.items():
        OpenAPI.model_validate(doc)
        assert json.loads((ROOT / name).read_text(encoding="utf-8")) == doc
    public = schemas["openapi-interactive.json"]
    private = schemas["openapi-v2.json"]
    assert len(public["paths"]) == 5
    assert len(private["paths"]) == 6
    root = "/agent/interactive-plans"
    plans = public["paths"]
    for path in (root, root + "/{taskId}/decisions"):
        assert "202" in plans[path]["post"]["responses"]
    assert plans[root]["post"]["parameters"][0]["name"] == "X-Preference-Revision"
    assert plans[root + "/{taskId}"]["delete"]["parameters"][1]["name"] == "Idempotency-Key"
    assert plans[root + "/{taskId}/events"]["get"]["parameters"][1]["name"] == "Last-Event-ID"
    for action in ("step", "start", "resume", "inspect", "stop"):
        post = private["paths"]["/internal/v2/plans/" + action]["post"]
        assert post["parameters"][0]["required"] and post["parameters"][0]["name"] == "X-AI-Owner"
        assert post["requestBody"]["required"]
        assert "stale_parent" in post["responses"]["409"]["description"]
    for doc in (public, private):
        assert doc["security"] == [{"Bearer": []}]
        for name, model in doc["components"]["schemas"].items():
            assert model["additionalProperties"] is False, name
    for field in ("threadId", "checkpointId", "interruptId", "graphGeneration", "userId"):
        assert field not in json.dumps(public)
    assert all(path.startswith("/internal/v2/") for path in private["paths"])
    app = create_app(SETTINGS, httpx.MockTransport(lambda _: pytest.fail()))
    with TestClient(app) as client:
        assert app.openapi() == schemas["openapi-v1.json"]
        for doc in (public, private):
            for path, methods in doc["paths"].items():
                for method in methods:
                    assert (
                        client.request(method, path.replace("{taskId}", "test")).status_code == 404
                    )
        response = client.post(
            "/internal/v1/plans/advance",
            headers={"Authorization": "Bearer test-only"},
            json=INTERNAL["step"]["body"],
        )
        assert response.status_code == 422 and response.json() == {"error": "invalid_request"}
