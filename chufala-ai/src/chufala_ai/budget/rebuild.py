"""Offline, fail-closed recovery of a *verified wait*. No HTTP route or automatic fallback."""

from uuid import UUID, uuid5

from langsmith import tracing_context

from chufala_ai.api.budget_protocol import (
    Choose,
    GraphRef,
    Interrupted,
    OperationResult,
    ResumeRequest,
    StartRequest,
)
from chufala_ai.budget import store
from chufala_ai.budget.driver import Driver, recover
from chufala_ai.budget.identity import Conflict, input_digest

type Archive = list[tuple[StartRequest | ResumeRequest, OperationResult]]


async def rebuild_wait(dsn: str, approved: Archive, target: GraphRef, epoch: int) -> Archive:
    """Require the entire trusted Java-side prefix AND matching sealed Python receipts.

    The caller must have suspended dispatch. Keep old operations immutable. Rehearse
    only pure budget operations, using separate maintenance IDs in a fresh generation.
    Never promote a partial reconstruction or manufacture an unconfirmed decision.
    """
    if not approved or not isinstance(approved[0][0], StartRequest) or target.expectedCheckpointId:
        raise Conflict
    first = approved[0][0]
    task_id = first.operation.taskId
    async with store.session(dsn, task_id) as (conn, held), conn.transaction():
        if not held:
            raise Conflict
        task = await store.one(conn, "SELECT * FROM budget_task WHERE task_id=%s", (task_id,))
        if (
            not task
            or task["revision"] != first.operation.graphRevision
            or task["generation"] + 1 != target.graphGeneration
            or first.graph.graphGeneration != task["generation"]
            or first.graph.threadId != str(task["thread_id"])
            or epoch <= task["max_epoch"]
            or task["head_id"] != approved[-1][1].checkpointId
        ):
            raise Conflict
        rows = await (
            await conn.execute(
                """
            SELECT * FROM budget_operation WHERE task_id=%s AND generation=%s
            ORDER BY checkpoint_id
        """,
                (task_id, task["generation"]),
            )
        ).fetchall()
        if len(rows) != len(approved):
            raise Conflict
        parent = None
        for row, (req, receipt) in zip(rows, approved, strict=True):
            if (
                row["phase"] != "DONE"
                or req.operation.taskId != task_id
                or req.graph.expectedCheckpointId != parent
                or req.graph.threadId != first.graph.threadId
                or req.graph.graphGeneration != task["generation"]
                or not isinstance(receipt.outcome, Interrupted)
                or req.operation.inputDigest != input_digest(req)
                or store.saved(req, row) != receipt
            ):
                raise Conflict
            parent = receipt.checkpointId
        with tracing_context(enabled=False):
            driver = Driver(conn, target)
            if await driver.chain():
                raise Conflict
            await conn.execute(
                """
                UPDATE budget_task SET generation=%s,thread_id=%s,head_id=NULL WHERE task_id=%s
            """,
                (target.graphGeneration, target.threadId, task_id),
            )
            return await replay(driver, approved, target, epoch)


async def replay(driver: Driver, approved: Archive, target: GraphRef, epoch: int) -> Archive:
    rebuilt: Archive = []
    head = None
    old_wait = None
    new_wait = None
    for old, receipt in approved:
        expected = receipt.outcome
        if not isinstance(expected, Interrupted):
            raise Conflict
        req = old.model_copy(deep=True)
        req.operation.operationId = str(uuid5(UUID(target.threadId), old.operation.operationId))
        req.operation.epoch = epoch
        req.graph.threadId = target.threadId
        req.graph.graphGeneration = target.graphGeneration
        if isinstance(req, ResumeRequest):
            if not old_wait or not new_wait or req.command.interruptId != old_wait.interruptId:
                raise Conflict
            req.graph.expectedCheckpointId = rebuilt[-1][1].checkpointId
            req.command.interruptId = new_wait.interruptId
            if isinstance(req.command, Choose):
                keys = [p.previewDigest for p in old_wait.options]
                if req.command.previewDigest not in keys:
                    raise Conflict
                req.command.previewDigest = new_wait.options[
                    keys.index(req.command.previewDigest)
                ].previewDigest
        req.operation.inputDigest = input_digest(req)
        req.operation = type(req.operation).model_validate(req.operation.model_dump())
        payload = driver.prepare(req, head, None)
        await store.reserve(driver.conn, req, None)
        if isinstance(req, ResumeRequest):
            if req.command.kind == "refresh":
                payload.resume["estimated_at"] = expected.draft.estimate.estimatedAt
            await driver.advance(req, payload, applying=True)
            payload = None
        else:
            payload["estimated_at"] = expected.draft.estimate.estimatedAt
        head = await driver.advance(req, payload, applying=False)
        result = recover(req, head)
        actual = result.outcome
        if (
            not isinstance(actual, Interrupted)
            or actual.draft != expected.draft
            or actual.reason != expected.reason
            or actual.refresh != expected.refresh
            or actual.interruptId == expected.interruptId
            or [p.change for p in actual.options] != [p.change for p in expected.options]
        ):
            raise Conflict
        await store.finish(driver.conn, result)
        rebuilt.append((req, result))
        old_wait, new_wait = expected, actual
    return rebuilt
