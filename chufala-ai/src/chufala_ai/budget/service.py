"""One internal request, with no Java history, tools or background work."""

import time
from uuid import uuid4

from langsmith import tracing_context

from chufala_ai.api.advance import Times
from chufala_ai.api.budget_protocol import (
    Inspection,
    InspectRequest,
    NoSolution,
    OperationResult,
    ResumeRequest,
    StepDone,
    StepRequest,
)
from chufala_ai.api.contracts import Usage
from chufala_ai.budget import store
from chufala_ai.budget.driver import Driver, recover
from chufala_ai.budget.identity import Conflict, Uncertain, Work, input_digest
from chufala_ai.models.deepseek import DeepSeek, SelectionFailure
from chufala_ai.planning.selection import validated_selection
from chufala_ai.planning.timetable import arrange, nearby_stays, schedule
from chufala_ai.planning.workflow import candidates, selection_input, weather
from chufala_ai.prompts import attractions_v1


async def step(conn: store.Connection, req: StepRequest, model: DeepSeek | None) -> OperationResult:
    op, state = req.operation, req.state
    used = [item for route in state.routes for item in route]
    places = {a.id: a for a in state.attractions}
    if len(places) != len(state.attractions) or len({h.id for h in state.hotels}) != len(
        state.hotels
    ):
        raise ValueError("duplicate candidate")
    if op.stepId != "FetchCandidates" and (len(places) > 50 or len(state.hotels) > 20):
        raise ValueError("too many candidates")
    if op.stepId not in ("FetchCandidates", "PlanItinerary") and (
        len(state.routes) != req.plan.dayNum
        or any(not 1 <= len(row) <= 6 for row in state.routes)
        or len(set(used)) != len(used)
        or not set(used) <= places.keys()
    ):
        raise ValueError("invalid routes")
    usage = None

    def result(outcome: StepDone | NoSolution):
        return OperationResult(
            operation=op, graph=None, checkpointId=None, usage=usage, outcome=outcome
        )

    insufficient = NoSolution(type="NO_SOLUTION", reason="insufficient_candidates")
    impossible = NoSolution(type="NO_SOLUTION", reason="no_legal_route")
    match op.stepId:
        case "FetchCandidates":
            delta = candidates(req)
            if len(delta.attractionIds) < req.plan.dayNum:
                return result(insufficient)
        case "PlanItinerary":
            if len(places) < req.plan.dayNum:
                return result(insufficient)
            selection = selection_input(req)
            if not model:
                raise Uncertain
            if req.deadlineEpochMs <= time.time() * 1000:
                raise TimeoutError
            call_id = uuid4().hex
            # Autocommit before touching the provider. A lost response, process
            # death or ambiguous commit leaves UNKNOWN, never a retryable lease.
            changed = await conn.execute(
                """
                UPDATE budget_operation SET phase='UNKNOWN',call_id=%s,model=%s,prompt=%s
                WHERE task_id=%s AND operation_id=%s AND phase='RESERVED'
            """,
                (call_id, model.model, attractions_v1.VERSION, op.taskId, op.operationId),
            )
            if changed.rowcount != 1:
                raise Uncertain
            usage = Usage(inputTokens=None, outputTokens=None)
            if req.deadlineEpochMs <= time.time() * 1000:
                raise TimeoutError
            try:
                raw = await model.generate(selection, usage, op.epoch, call_id=call_id)
                selected = validated_selection(selection, raw, usage)
                delta = arrange(req, selected.schedules)
            except SelectionFailure as exc:
                if exc.status == 504:
                    raise TimeoutError from exc
                raise Uncertain from exc
            if delta.conflictDay is not None:
                return result(impossible)
        case "WeatherInquiry":
            if not state.queriedAt:
                raise ValueError("missing query time")
            delta = weather(req)
        case "DistanceCalculation":
            times = [
                schedule([places[i] for i in row], req.plan.constraints) for row in state.routes
            ]
            if not all(times):
                return result(impossible)
            delta = Times(starts=[row for row in times if row])
        case "RecommendHotel":
            delta = nearby_stays(req)
        case _:
            raise ValueError("unknown step")
    return result(StepDone(type="STEP_DONE", delta=delta))


async def execute(dsn: str, req: Work, model: DeepSeek | None) -> OperationResult:
    if input_digest(req) != req.operation.inputDigest:
        raise ValueError("noncanonical input digest")
    async with store.session(dsn, req.operation.taskId) as (conn, held):
        if not held:
            raise BlockingIOError
        task, row = await store.lookup(conn, req)
        phase = row and row["phase"]
        if phase == "UNKNOWN":
            await store.reserve(conn, req, row)
            raise Uncertain
        if phase == "CONFIRM_REQUIRED":
            raise Conflict
        if isinstance(req, StepRequest):
            if task and task["thread_id"] and not row:
                raise Conflict
            await store.reserve(conn, req, row)
            if row and phase == "DONE":
                return store.saved(req, row)
            result = await step(conn, req, model)
        else:
            with tracing_context(enabled=False):
                driver = Driver(conn, req.graph)
                head = await driver.verify(task, seal=row is None)
                if row and phase == "DONE":
                    receipt = store.saved(req, row)
                    await store.reserve(conn, req, row)
                    return receipt
                payload = driver.prepare(req, head, row)
                await store.reserve(conn, req, row)
                if phase != "CHECKPOINT":
                    if isinstance(req, ResumeRequest) and phase != "APPLIED":
                        await driver.advance(req, payload, applying=True)
                        payload = None
                    head = await driver.advance(req, payload, applying=False)
                result = recover(req, head)
        await store.finish(conn, result)
        return result


async def inspect(dsn: str, req: InspectRequest) -> Inspection:
    def answer(status, result=None):
        return Inspection(status=status, operation=req.operation, graph=req.graph, result=result)

    async with store.session(dsn, req.operation.taskId) as (conn, held):
        if not held:
            return answer("IN_FLIGHT")
        try:
            task, row = await store.lookup(conn, req)
        except Uncertain:
            return answer("UNKNOWN")
        try:
            head = None
            if req.graph:
                with tracing_context(enabled=False):
                    head = await Driver(conn, req.graph).verify(task)
            if not row:
                if req.graph and req.graph.expectedCheckpointId != (task and task["head_id"]):
                    return answer("UNKNOWN")
                return answer("NOT_FOUND")
            if row["phase"] == "DONE":
                return answer("FOUND", store.saved(req, row))
            if row["phase"] == "CHECKPOINT":
                return answer("FOUND", recover(req, head))
            if row["phase"] == "RESERVED":
                return answer("NOT_FOUND")
            return answer("UNKNOWN")
        except (Conflict, KeyError, ValueError, TypeError):
            return answer("UNKNOWN")
