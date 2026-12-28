"""Drive one graph with the same PostgreSQL session used by the caller's ledger."""

from typing import Any, cast

from langchain_core.runnables import RunnableConfig
from langgraph.checkpoint.postgres.aio import AsyncPostgresSaver
from langgraph.checkpoint.serde.jsonplus import JsonPlusSerializer
from langgraph.types import Command, StateSnapshot
from psycopg.rows import DictRow

from chufala_ai.api.budget_protocol import (
    GraphRef,
    Interrupted,
    OperationResult,
    ResumeRequest,
    StartRequest,
)
from chufala_ai.budget.identity import Binding, Conflict, digest, marker, ref
from chufala_ai.budget.store import Connection, finish, one
from chufala_ai.planning.budget_graph import State, build, command, initial


def outcome(head: StateSnapshot) -> dict:
    data = head.values["outcome"]
    if data.get("type") == "INTERRUPTED":
        if head.next != ("wait",) or len(head.interrupts) != 1 or head.interrupts[0].value != data:
            raise Conflict
        return {**data, "interruptId": head.interrupts[0].id}
    if head.next or head.interrupts or data.get("type") not in ("READY_TO_SAVE", "NO_SOLUTION"):
        raise Conflict
    return data


def checkpoint(head: StateSnapshot) -> str:
    return head.config.get("configurable", {})["checkpoint_id"]


class Driver:
    def __init__(self, conn: Connection, graph: GraphRef):
        self.conn = conn
        self.thread = graph.threadId
        self.config: RunnableConfig = {
            "configurable": {"thread_id": self.thread},
            "recursion_limit": 8,
        }
        self.graph = build(
            AsyncPostgresSaver(conn, serde=JsonPlusSerializer(allowed_msgpack_modules=None))
        )

    async def chain(self) -> list[str]:
        rows = await self.conn.execute(
            """
            SELECT checkpoint_id, parent_checkpoint_id FROM checkpoints
            WHERE thread_id=%s AND checkpoint_ns='' ORDER BY checkpoint_id
        """,
            (self.thread,),
        )
        parents = []
        previous = None
        async for row in rows:
            if row["parent_checkpoint_id"] != previous:
                raise Conflict
            previous = row["checkpoint_id"]
            parents.append(previous)
        return parents

    @staticmethod
    def proof(head: StateSnapshot, parents: list[str]) -> str:
        if (
            not parents
            or parents[-1] != checkpoint(head)
            or (head.parent_config or {}).get("configurable", {}).get("checkpoint_id")
            != (parents[-2] if len(parents) > 1 else None)
        ):
            raise Conflict
        return digest([parents, head.values, head.next, [(i.id, i.value) for i in head.interrupts]])

    async def verify(self, task: DictRow | None, *, seal: bool = False) -> StateSnapshot | None:
        """Check both the saver lineage and the logical parent chain, including old receipts."""
        parents = await self.chain()
        expected = task and task["head_id"]
        if not parents and not expected:
            if (
                task
                and task["thread_id"]
                and await one(
                    self.conn,
                    "SELECT 1 FROM budget_operation WHERE task_id=%s AND generation=%s AND checkpoint_id IS NOT NULL LIMIT 1",
                    (task["task_id"], task["generation"]),
                )
            ):
                raise Conflict
            return None
        if (
            not task
            or not parents
            or parents[-1] != expected
            or str(task["thread_id"]) != self.thread
        ):
            raise Conflict
        rows = await self.conn.execute(
            """
            SELECT * FROM budget_operation WHERE task_id=%s AND generation=%s
            AND checkpoint_id IS NOT NULL ORDER BY checkpoint_id
        """,
            (task["task_id"], task["generation"]),
        )
        prev = None
        last = None
        version = 0
        async for row in rows:
            graph = row["graph_ref"]
            if (
                graph["expectedCheckpointId"] != prev
                or graph["baseDraftVersion"] != version
                or graph["threadId"] != self.thread
                or graph["graphGeneration"] != task["generation"]
                or row["checkpoint_id"] not in parents
                or (last and last["phase"] != "DONE")
            ):
                raise Conflict
            if row["phase"] == "DONE":
                data = row["result"]
                if not data or digest(data) != row["result_digest"]:
                    raise Conflict
                receipt = OperationResult.model_validate(data)
                if (
                    receipt.operation.taskId != str(task["task_id"])
                    or receipt.operation.operationId != str(row["operation_id"])
                    or receipt.operation.inputDigest != row["input_digest"]
                    or receipt.checkpointId != row["checkpoint_id"]
                    or data["graph"] != graph
                ):
                    raise Conflict
                if isinstance(receipt.outcome, Interrupted):
                    version = receipt.outcome.draft.draftVersion
                elif receipt.checkpointId != expected:
                    raise Conflict
            elif row["phase"] not in ("APPLIED", "CHECKPOINT"):
                raise Conflict
            prev = row["checkpoint_id"]
            last = row
        if not last or prev != expected:
            raise Conflict
        head = await self.graph.aget_state(self.config)
        if self.proof(head, parents) != last["proof"]:
            raise Conflict
        binding = head.values["binding"]
        op = binding["operation"]
        if (
            op["taskId"] != str(task["task_id"])
            or op["graphRevision"] != task["revision"]
            or op["operationId"] != str(last["operation_id"])
            or op["inputDigest"] != last["input_digest"]
            or binding["graph"] != last["graph_ref"]
        ):
            raise Conflict
        if last["phase"] == "APPLIED":
            if head.next != ("review",) or head.interrupts or head.values.get("action"):
                raise Conflict
        else:
            data = outcome(head)
            if last["phase"] == "DONE" and last["result"]["outcome"] != data:
                raise Conflict
            if seal and last["phase"] == "CHECKPOINT":
                # A read-only inspect may have let Java accept the transition
                # before finish(). Seal it while this is still the proven head.
                original = OperationResult.model_validate(
                    {
                        **binding,
                        "operation": dict(op, epoch=task["max_epoch"]),
                        "outcome": data,
                        "checkpointId": expected,
                        "usage": None,
                    }
                )
                await finish(self.conn, original)
        return head

    def prepare(
        self, req: StartRequest | ResumeRequest, head: StateSnapshot | None, row: DictRow | None
    ) -> Any:
        if row and row["phase"] in ("CHECKPOINT", "APPLIED"):
            if not head or head.values["binding"] != marker(req):
                raise Conflict
            return None
        if isinstance(req, StartRequest):
            if head:
                raise Conflict
            return initial(req)
        if not head or checkpoint(head) != req.graph.expectedCheckpointId:
            raise Conflict
        data = outcome(head)
        if data["type"] != "INTERRUPTED":
            raise Conflict
        verified = command(cast(State, head.values), Interrupted.model_validate(data), req)
        return Command(resume=verified)

    async def advance(
        self, req: StartRequest | ResumeRequest, payload: Any, *, applying: bool
    ) -> StateSnapshot:
        # Commit the consumed choice and its marker atomically. A crash inside the
        # phase rolls pending writes back too. Only pure review may follow APPLIED.
        async with self.conn.transaction():
            result = await self.graph.ainvoke(
                payload,
                self.config,
                durability="sync",
                interrupt_after=["apply_choice"] if applying else None,
            )
            head = await self.graph.aget_state(self.config)
            if head.values["binding"] != marker(req):
                raise Conflict
            if applying:
                if head.next != ("review",) or head.interrupts or head.values.get("action"):
                    raise Conflict
            else:
                outcome(head)
                if tuple(result.get("__interrupt__", ())) != head.interrupts:
                    raise Conflict
            key = checkpoint(head)
            parents = await self.chain()
            proof = self.proof(head, parents)
            if (
                req.graph.expectedCheckpointId
                and req.graph.expectedCheckpointId not in parents[:-1]
            ):
                raise Conflict
            await self.conn.execute(
                "UPDATE budget_task SET head_id=%s WHERE task_id=%s", (key, req.operation.taskId)
            )
            changed = await self.conn.execute(
                """
                UPDATE budget_operation SET checkpoint_id=%s,proof=%s,phase=%s
                WHERE task_id=%s AND operation_id=%s AND phase IN ('RESERVED','APPLIED')
            """,
                (
                    key,
                    proof,
                    "APPLIED" if applying else "CHECKPOINT",
                    req.operation.taskId,
                    req.operation.operationId,
                ),
            )
            if changed.rowcount != 1:
                raise Conflict
        return head


def recover(req: Binding, head: StateSnapshot | None) -> OperationResult:
    if not head or head.values["binding"] != marker(req):
        raise Conflict
    return OperationResult.model_validate(
        {
            "operation": req.operation,
            "graph": ref(req),
            "outcome": outcome(head),
            "usage": None,
            "checkpointId": checkpoint(head),
        }
    )
