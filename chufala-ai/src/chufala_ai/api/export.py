"""Separate the opt-in internal protocol and offline browser contract from v1."""

import argparse
import json
from pathlib import Path
from typing import Any

from fastapi.openapi.utils import get_openapi
from fastapi.routing import APIRoute
from pydantic import BaseModel
from pydantic.json_schema import models_json_schema

from chufala_ai.api import budget_protocol as internal
from chufala_ai.api import interactive as browser
from chufala_ai.main import app

PUBLIC = "/agent/interactive-plans"
INTERNAL = "/internal/v2"
REF = "#/components/schemas/{model}"


def legacy() -> dict:
    routes = [
        route
        for route in app.routes
        if isinstance(route, APIRoute)
        and (route.path in {"/live", "/ready"} or route.path.startswith("/internal/v1/"))
    ]
    return get_openapi(title=app.title, version=app.version, routes=routes)


def parameter(name: str, location: str, pattern: str | None = None, required: bool = True):
    schema = {"type": "string", "minLength": 1}
    if pattern:
        schema["pattern"] = pattern
    return {"name": name, "in": location, "required": required, "schema": schema}


def pilot(*, public: bool) -> dict:
    models: set[type[BaseModel]] = set()
    paths: dict[str, Any] = {}
    errors = (
        {
            401: "unauthorized",
            403: "not_allowed",
            404: "not_found",
            409: "request_conflict, stale_draft, stale_interaction, invalid_option, saving, active_task",
            410: "expired",
            422: "invalid_request",
            503: "unavailable",
        }
        if public
        else {
            401: "unauthorized",
            409: "wrong_owner, in_flight, stale_parent",
            422: "invalid_request",
            503: "unavailable",
            504: "deadline",
        }
    )

    def content(model: type[BaseModel], media: str = "application/json"):
        models.add(model)
        return {media: {"schema": {"$ref": REF.format(model=model.__name__)}}}

    failure = content(browser.PlanError if public else internal.InternalError)

    def endpoint(
        method: str,
        path: str,
        name: str,
        response: type[BaseModel],
        request: type[BaseModel] | None = None,
        parameters: tuple = (),
    ):
        event = response is browser.PlanEvent
        status = "202" if public and method == "post" else "200"
        success = {
            "description": (
                "SSE frames. id = data.eventSeq, event = event, data = JSON snapshot."
                if event
                else "Accepted"
                if status == "202"
                else "OK"
            ),
            "content": content(response, "text/event-stream" if event else "application/json"),
        }
        op: dict[str, Any] = {
            "operationId": name,
            "parameters": list(parameters),
            "responses": {
                status: success,
                **{str(k): {"description": v, "content": failure} for k, v in errors.items()},
            },
        }
        if request:
            op["requestBody"] = {"required": True, "content": content(request)}
        paths.setdefault((PUBLIC if public else INTERNAL) + path, {})[method] = op

    if public:
        uuid = browser.CreatePlan.model_json_schema()["properties"]["requestId"]["pattern"]
        task = parameter("taskId", "path", uuid)
        endpoint("get", "/capabilities", "capabilities", browser.CapabilitiesResult)
        endpoint(
            "post",
            "",
            "createPlan",
            browser.CreatedResult,
            browser.CreatePlan,
            (parameter("X-Preference-Revision", "header", required=False),),
        )
        endpoint(
            "get",
            "",
            "listPlans",
            browser.ListResult,
            parameters=(
                parameter("createRequestId", "query", uuid, False),
                parameter("cursor", "query", required=False),
            ),
        )
        endpoint("get", "/{taskId}", "snapshot", browser.SnapshotResult, parameters=(task,))
        endpoint(
            "post",
            "/{taskId}/decisions",
            "decide",
            browser.AcceptedResult,
            browser.Decision,
            (task,),
        )
        endpoint(
            "delete",
            "/{taskId}",
            "cancel",
            browser.CancelledResult,
            parameters=(task, parameter("Idempotency-Key", "header", uuid)),
        )
        endpoint(
            "get",
            "/{taskId}/events",
            "events",
            browser.PlanEvent,
            parameters=(
                task,
                parameter("Last-Event-ID", "header", r"^(0|[1-9][0-9]{0,18})$", False),
            ),
        )
    else:
        endpoint("get", "/capabilities", "graphCapabilities", internal.GraphCapabilities)
        owner = parameter("X-AI-Owner", "header", "^[a-f0-9]{32}$")
        for name, request, response in (
            ("step", internal.StepRequest, internal.OperationResult),
            ("start", internal.StartRequest, internal.OperationResult),
            ("resume", internal.ResumeRequest, internal.OperationResult),
            ("inspect", internal.InspectRequest, internal.Inspection),
            ("stop", internal.StopRequest, internal.StopReceipt),
        ):
            endpoint("post", f"/plans/{name}", name, response, request, (owner,))

    _, schema = models_json_schema(
        [(model, "validation") for model in sorted(models, key=lambda m: m.__name__)],
        ref_template=REF,
    )
    return {
        "openapi": "3.1.0",
        "info": {
            "title": "Interactive plans" if public else "Internal budget graph",
            "version": "2.1.0",
            "description": (
                "Offline only. An affordable refresh requires WAITING_FINAL / price_changed and a new confirmed decision."
                if public
                else "Private budget-pilot-2. Disabled unless AI_BUDGET_GRAPH_ENABLED=true. A refresh invalidates the interaction and cannot return READY_TO_SAVE."
            ),
        },
        "security": [{"Bearer": []}],
        "paths": paths,
        "components": {
            "securitySchemes": {"Bearer": {"type": "http", "scheme": "bearer"}},
            "schemas": schema["$defs"],
        },
    }


def documents():
    return {
        "openapi-v1.json": legacy(),
        "openapi-v2.json": pilot(public=False),
        "openapi-interactive.json": pilot(public=True),
    }


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--check", action="store_true", help="Fail on missing or stale documents")
    args = parser.parse_args()
    for name, schema in documents().items():
        path = Path(name)
        data = json.dumps(schema, indent=2, ensure_ascii=False) + "\n"
        if args.check:
            if not path.is_file() or path.read_text(encoding="utf-8") != data:
                raise SystemExit(f"Missing or outdated: {path}")
        else:
            path.write_text(data, encoding="utf-8", newline="\n")
