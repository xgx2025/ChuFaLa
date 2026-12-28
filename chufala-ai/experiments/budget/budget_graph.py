"""Offline orchestration experiment. There is no Java persistence or public route here."""

from typing import Any, Literal, TypedDict

from chufala_ai.api.advance import Advance
from chufala_ai.planning.budget_options import Change, apply_change, options
from chufala_ai.planning.workflow import estimate
from langgraph.graph import END, START, StateGraph
from langgraph.types import Command, interrupt
from pydantic import BaseModel, ConfigDict, Field

MAX_REVISIONS = 2
GRAPH_REVISION = "budget-lab-1"
Action = Literal["lodging", "tickets", "accept"]


class Decision(BaseModel):
    model_config = ConfigDict(strict=True, extra="forbid")
    request_id: str = Field(min_length=1, max_length=64)
    interaction_id: str
    base_version: int = Field(ge=1)
    action: Action


class State(TypedDict, total=False):
    graph_revision: str
    snapshot: dict[str, Any]
    version: int
    receipts: list[dict[str, Any]]
    budget: dict[str, Any]
    status: str
    reason: str
    choices: list[dict[str, Any]]
    pending: dict[str, Any] | None


def initial(snapshot: Advance) -> State:
    return {
        "graph_revision": GRAPH_REVISION,
        "snapshot": snapshot.model_dump(mode="json"),
        "version": 1,
        "receipts": [],
    }


def review(state: State) -> State:
    req = Advance.model_validate(state["snapshot"])
    price = estimate(req)
    changes = []
    if not price.overBudgetCents:
        reason = "missing" if price.missing else "within_estimate"
    elif state["version"] - 1 >= MAX_REVISIONS:
        reason = "limit"
    else:
        changes = options(req)
        reason = "over_budget" if changes else "no_savings"
    status = "WAITING_CHOICE" if changes else "WAITING_FINAL"
    if reason == "within_estimate":
        status = "READY_TO_SAVE"
    return {
        "budget": price.model_dump(mode="json"),
        "choices": [item.model_dump() for item in changes],
        "status": status,
        "reason": reason,
    }


def card(state: State) -> dict:
    # One immutable offer per version in this experiment. No price refresh or reissue.
    return {
        "interaction_id": f"{state['snapshot']['taskId']}:{state['version']}",
        "base_version": state["version"],
        "reason": state["reason"],
        "choices": state["choices"],
        "budget": state["budget"],
    }


def check(state: State, reply: Decision) -> bool:
    """Simulate the Java caller's preconditions, before entering a suspended node."""
    for receipt in state["receipts"]:
        if receipt["request_id"] == reply.request_id:
            if receipt != reply.model_dump():
                raise ValueError("request conflict")
            return False
    if (
        reply.base_version != state["version"]
        or reply.interaction_id != card(state)["interaction_id"]
    ):
        raise ValueError("stale choice")
    allowed = [item["direction"] for item in state["choices"]]
    if state["status"] == "WAITING_FINAL":
        allowed = ["accept"]
    if state["status"] == "READY_TO_SAVE" or reply.action not in allowed:
        raise ValueError("invalid action")
    return True


def decide(state: State) -> State:
    reply = Decision.model_validate(state["pending"])
    if not check(state, reply):
        raise ValueError("duplicate in apply")
    update: State = {"receipts": [*state["receipts"], reply.model_dump()], "pending": None}
    if reply.action == "accept":
        return {**update, "status": "READY_TO_SAVE", "reason": "accepted"}
    offer = next(item for item in state["choices"] if item["direction"] == reply.action)
    revised = apply_change(Advance.model_validate(state["snapshot"]), Change.model_validate(offer))
    return {
        **update,
        "snapshot": revised.model_dump(mode="json"),
        "version": state["version"] + 1,
    }


def plain(state: State, reply: Decision | None = None) -> State:
    if reply is not None:
        if not check(state, reply):
            return state
        state = {**state, **decide({**state, "pending": reply.model_dump()})}
        if state["status"] == "READY_TO_SAVE":
            return state
    return {**state, **review(state)}


def wait_for_user(state: State) -> State:
    return {"pending": interrupt(card(state))}


def build(saver, *, review_node=review):
    graph = StateGraph(State)
    graph.add_node("review", review_node)
    graph.add_node("wait", wait_for_user)
    graph.add_node("apply", decide)
    graph.add_edge(START, "review")
    graph.add_conditional_edges(
        "review", lambda s: END if s["status"] == "READY_TO_SAVE" else "wait"
    )
    graph.add_edge("wait", "apply")
    graph.add_conditional_edges(
        "apply", lambda s: END if s["status"] == "READY_TO_SAVE" else "review"
    )
    return graph.compile(checkpointer=saver)


async def head(graph, task_id: str):
    snap = await graph.aget_state({"configurable": {"thread_id": task_id}})
    if not snap.values:
        raise ValueError("unknown task")
    if snap.values.get("graph_revision") != GRAPH_REVISION:
        raise ValueError("unsupported revision")
    if snap.values["snapshot"]["taskId"] != task_id:
        raise ValueError("wrong thread")
    return snap


async def recover_review(graph, task_id: str, reply: Decision) -> State:
    """Only continue a committed substitution whose pure review is still pending."""
    snap = await head(graph, task_id)
    state = snap.values
    if (
        snap.next != ("review",)
        or snap.interrupts
        or state["pending"] is not None
        or state["receipts"][-1:] != [reply.model_dump()]
        or state["version"] != reply.base_version + 1
    ):
        raise ValueError("cannot confirm substitution")
    await graph.ainvoke(None, {"configurable": {"thread_id": task_id}}, durability="sync")
    return await load(graph, task_id)


async def load(graph, task_id: str) -> State:
    snap = await head(graph, task_id)
    state = snap.values
    if state["status"] == "READY_TO_SAVE":
        if snap.next or snap.interrupts:
            raise ValueError("incomplete result")
    elif snap.next != ("wait",) or [i.value for i in snap.interrupts] != [card(state)]:
        raise ValueError("unconfirmed pause")
    return state


async def start(graph, req: Advance) -> State:
    config = {"configurable": {"thread_id": req.taskId}}
    if (await graph.aget_state(config)).values:
        raise ValueError("existing task")
    await graph.ainvoke(initial(req), config, durability="sync")
    return await load(graph, req.taskId)


async def resume(graph, task_id: str, reply: Decision) -> State:
    state = await load(graph, task_id)
    if check(state, reply):
        await graph.ainvoke(
            Command(resume=reply.model_dump()),
            {"configurable": {"thread_id": task_id}},
            durability="sync",
        )
        return await load(graph, task_id)
    return state
