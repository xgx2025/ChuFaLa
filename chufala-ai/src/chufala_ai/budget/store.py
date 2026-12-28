"""Private PostgreSQL ledger. A session lock lives exactly as long as its saver connection."""

import asyncio
import os
from contextlib import asynccontextmanager
from typing import Any, LiteralString

from langgraph.checkpoint.postgres.aio import AsyncPostgresSaver
from psycopg import AsyncConnection, Error
from psycopg.rows import DictRow, dict_row
from psycopg.types.json import Jsonb

from chufala_ai.api.budget_protocol import OperationResult
from chufala_ai.budget.identity import Binding, Conflict, Uncertain, digest, ref

Connection = AsyncConnection[DictRow]

# The application's migration is separate from LangGraph's own numbered migrations.
DDL = """
CREATE TABLE IF NOT EXISTS budget_task (
    task_id uuid PRIMARY KEY,
    revision text NOT NULL,
    generation integer NOT NULL,
    thread_id uuid UNIQUE,
    max_epoch integer NOT NULL,
    owner_op uuid NOT NULL,
    selection_id uuid,
    head_id text
);
COMMENT ON COLUMN budget_task.task_id IS 'Java 分配的规划任务号';
COMMENT ON COLUMN budget_task.revision IS '任务固定的图修订';
COMMENT ON COLUMN budget_task.generation IS '当前允许写入的图代';
COMMENT ON COLUMN budget_task.thread_id IS '本代独占的图线程';
COMMENT ON COLUMN budget_task.max_epoch IS '已取得执行权的最高批次';
COMMENT ON COLUMN budget_task.owner_op IS '最高批次对应的逻辑操作号';
COMMENT ON COLUMN budget_task.selection_id IS '选点操作号，明细丢失也禁止重新发起推理';
COMMENT ON COLUMN budget_task.head_id IS '与 saver 同事务写入的最新检查点';

CREATE TABLE IF NOT EXISTS budget_operation (
    task_id uuid NOT NULL REFERENCES budget_task,
    generation integer NOT NULL,
    operation_id uuid NOT NULL,
    step text NOT NULL,
    input_digest text NOT NULL,
    graph_ref jsonb,
    phase text NOT NULL CHECK (phase IN ('RESERVED','UNKNOWN','APPLIED','CHECKPOINT','DONE','CONFIRM_REQUIRED')),
    checkpoint_id text,
    proof text,
    result jsonb,
    result_digest text,
    call_id text UNIQUE,
    model text,
    prompt text,
    PRIMARY KEY(task_id,generation,operation_id),
    UNIQUE(task_id,operation_id),
    UNIQUE(task_id,generation,checkpoint_id)
);
CREATE UNIQUE INDEX IF NOT EXISTS budget_single_step ON budget_operation(task_id, step)
    WHERE step <> 'Budget';
CREATE UNIQUE INDEX IF NOT EXISTS budget_parent ON budget_operation
    (task_id,generation,coalesce(graph_ref->>'expectedCheckpointId','')) WHERE step='Budget';
CREATE UNIQUE INDEX IF NOT EXISTS budget_thread ON budget_operation
    ((graph_ref->>'threadId')) WHERE step='Budget' AND graph_ref->>'expectedCheckpointId' IS NULL;
COMMENT ON COLUMN budget_operation.task_id IS '所属任务号';
COMMENT ON COLUMN budget_operation.generation IS '图代，图前步骤为零';
COMMENT ON COLUMN budget_operation.operation_id IS '跨接管不变的逻辑操作号';
COMMENT ON COLUMN budget_operation.step IS '逻辑节点，每个图前步骤只执行一次';
COMMENT ON COLUMN budget_operation.input_digest IS '去除批次、期限和操作号后的规范输入摘要';
COMMENT ON COLUMN budget_operation.graph_ref IS '线程、代次、预期父检查点和基版';
COMMENT ON COLUMN budget_operation.phase IS '预留、推理不明、差异已应用、图已落盘、待重确认或回执已封存';
COMMENT ON COLUMN budget_operation.checkpoint_id IS '本操作最近一次已核实的检查点';
COMMENT ON COLUMN budget_operation.proof IS '检查点父链、状态、后继及中断摘要';
COMMENT ON COLUMN budget_operation.result IS '经校验的结构化增量、用量及原始执行标识';
COMMENT ON COLUMN budget_operation.result_digest IS '回执完整性摘要';
COMMENT ON COLUMN budget_operation.call_id IS '发出模型请求前持久化的唯一调用号';
COMMENT ON COLUMN budget_operation.model IS '选点模型标识';
COMMENT ON COLUMN budget_operation.prompt IS '选点提示词版本';
"""


async def one(conn: Connection, sql: LiteralString, params: tuple = ()) -> DictRow | None:
    return await (await conn.execute(sql, params)).fetchone()


async def connect(dsn: str) -> Connection:
    if not dsn:
        raise ValueError("missing private graph DSN")
    return await Connection.connect(
        dsn,
        autocommit=True,
        row_factory=dict_row,
        connect_timeout=3,
        application_name="chufala-budget",
        prepare_threshold=0,
    )


async def initialize(dsn: str) -> None:
    async with await connect(dsn) as conn:
        await conn.execute("SELECT pg_advisory_lock(420041, 1)")
        await AsyncPostgresSaver(conn).setup()
        async with conn.transaction():
            await conn.execute(DDL, prepare=False)


async def ready(dsn: str) -> bool:
    try:
        async with asyncio.timeout(4), await connect(dsn) as conn:
            await check_version(conn)
            await conn.execute("""
                SELECT t.head_id,t.selection_id,o.proof,o.result_digest,c.checkpoint,b.blob,w.task_path
                FROM budget_task t,budget_operation o,checkpoints c,checkpoint_blobs b,
                     checkpoint_writes w LIMIT 0
            """)
            return True
    except (Error, TimeoutError, ValueError, OSError, Uncertain):
        return False


@asynccontextmanager
async def session(dsn: str, task_id: str):
    # No pool, lock renewal or reconnect. Even a dropped connection during inference
    # cannot commit on another backend. A failed try-lock never queues a writer.
    async with await connect(dsn) as conn:
        await check_version(conn)
        row = await one(
            conn, "SELECT pg_try_advisory_lock(hashtextextended(%s, 0)) AS held", (task_id,)
        )
        yield conn, bool(row and row["held"])


async def check_version(conn: Connection) -> None:
    row = await one(
        conn, "SELECT max(v) AS latest, count(*) AS revisions FROM checkpoint_migrations"
    )
    n = len(AsyncPostgresSaver.MIGRATIONS)
    if not row or row["latest"] != n - 1 or row["revisions"] != n:
        raise Uncertain


async def lookup(conn: Connection, req: Binding) -> tuple[DictRow | None, DictRow | None]:
    op, graph = req.operation, ref(req)
    task = await one(conn, "SELECT * FROM budget_task WHERE task_id=%s", (op.taskId,))
    if task and (
        task["revision"] != op.graphRevision
        or task["max_epoch"] > op.epoch
        or (task["max_epoch"] == op.epoch and str(task["owner_op"]) != op.operationId)
        or (
            graph
            and (
                task["generation"] != graph.graphGeneration
                or task["thread_id"]
                and str(task["thread_id"]) != graph.threadId
            )
        )
    ):
        raise Conflict
    if not task and graph and graph.graphGeneration != 1:
        raise Conflict
    receipt = await one(
        conn,
        """
        SELECT * FROM budget_operation WHERE task_id=%s AND operation_id=%s
    """,
        (op.taskId, op.operationId),
    )
    if receipt and (
        receipt["step"] != op.stepId
        or receipt["input_digest"] != op.inputDigest
        or receipt["graph_ref"] != (graph.model_dump() if graph else None)
    ):
        raise Conflict
    if (
        task
        and not receipt
        and (
            str(task["owner_op"]) == op.operationId
            or (op.stepId == "PlanItinerary" and task["selection_id"] is not None)
        )
    ):
        if op.stepId == "PlanItinerary" and str(task["selection_id"]) != op.operationId:
            raise Conflict
        raise Uncertain
    if task and not receipt:
        blocked = await one(
            conn,
            """
            SELECT 1 FROM budget_operation WHERE task_id=%s
            AND phase IN ('UNKNOWN','CONFIRM_REQUIRED','APPLIED','RESERVED') LIMIT 1
        """,
            (op.taskId,),
        )
        if blocked:
            raise Conflict
    return task, receipt


async def reserve(conn: Connection, req: Binding, existing: DictRow | None) -> None:
    op, graph = req.operation, ref(req)
    async with conn.transaction():
        await conn.execute(
            """
            INSERT INTO budget_task(task_id,revision,generation,thread_id,max_epoch,owner_op)
            VALUES (%s,%s,%s,%s,%s,%s)
            ON CONFLICT(task_id) DO UPDATE SET max_epoch=excluded.max_epoch,
                owner_op=excluded.owner_op,thread_id=coalesce(budget_task.thread_id,excluded.thread_id)
            WHERE budget_task.max_epoch<excluded.max_epoch OR budget_task.owner_op<>excluded.owner_op
        """,
            (
                op.taskId,
                op.graphRevision,
                graph.graphGeneration if graph else 1,
                graph.threadId if graph else None,
                op.epoch,
                op.operationId,
            ),
        )
        if not existing:
            if op.stepId == "PlanItinerary":
                changed = await conn.execute(
                    """
                    UPDATE budget_task SET selection_id=%s WHERE task_id=%s AND selection_id IS NULL
                """,
                    (op.operationId, op.taskId),
                )
                if changed.rowcount != 1:
                    raise Conflict
            await conn.execute(
                """
                INSERT INTO budget_operation(task_id,generation,operation_id,step,input_digest,
                                             graph_ref,phase)
                VALUES (%s,%s,%s,%s,%s,%s,'RESERVED')
            """,
                (
                    op.taskId,
                    graph.graphGeneration if graph else 0,
                    op.operationId,
                    op.stepId,
                    op.inputDigest,
                    Jsonb(graph.model_dump()) if graph else None,
                ),
            )


async def finish(conn: Connection, result: OperationResult) -> None:
    op = result.operation
    data = result.model_dump(mode="json")
    changed = await conn.execute(
        """
        UPDATE budget_operation SET phase='DONE', result=%s, result_digest=%s
        WHERE task_id=%s AND operation_id=%s AND phase IN ('RESERVED','UNKNOWN','CHECKPOINT')
    """,
        (Jsonb(data), digest(data), op.taskId, op.operationId),
    )
    if changed.rowcount != 1:
        raise Conflict


def saved(req: Binding, row: dict[str, Any]) -> OperationResult:
    data = row["result"]
    if not data or digest(data) != row["result_digest"]:
        raise Conflict
    result = OperationResult.model_validate(data)
    if (
        result.operation.model_copy(update={"epoch": req.operation.epoch}) != req.operation
        or result.graph != ref(req)
        or result.checkpointId != row["checkpoint_id"]
    ):
        raise Conflict
    # Return the current caller's lease envelope. Never edit the original receipt.
    return result.model_copy(update={"operation": req.operation})


if __name__ == "__main__":
    try:
        asyncio.run(
            initialize(os.environ.get("AI_BUDGET_GRAPH_DSN", "")),
            loop_factory=asyncio.SelectorEventLoop,
        )
    except (Error, TimeoutError, ValueError, OSError) as exc:
        raise SystemExit(f"Budget store initialization failed ({type(exc).__name__})") from None
    print("Budget store initialized")
