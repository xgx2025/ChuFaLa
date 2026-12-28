"""Pure budget nodes. Only the driver may select a thread or send a resume command."""

from datetime import UTC, datetime
from typing import TypedDict

from langgraph.checkpoint.base import BaseCheckpointSaver
from langgraph.graph import END, START, StateGraph
from langgraph.types import interrupt

from chufala_ai.api.budget_protocol import (
    BudgetInput,
    Choose,
    Draft,
    Interrupted,
    NoSolution,
    Preview,
    Ready,
    ResumeRequest,
    StartRequest,
)
from chufala_ai.api.interactive import Estimate, SingleChange, WaitReason
from chufala_ai.budget.identity import Conflict, digest, evidence, marker, projection
from chufala_ai.planning.budget_options import Change, apply_change, options
from chufala_ai.planning.timetable import schedule
from chufala_ai.planning.workflow import estimate


class State(TypedDict):
    binding: dict
    snapshot: dict
    version: int
    revisions: int
    refreshes: int
    consumed: list[str]
    previous: dict | None
    delta: dict | None
    action: dict | None
    refresh: dict | None
    accepted: bool
    outcome: dict
    estimated_at: str


def initial(req: StartRequest) -> State:
    return State(
        binding=marker(req),
        snapshot=req.snapshot.model_dump(mode="json"),
        version=1,
        revisions=0,
        refreshes=0,
        consumed=[],
        previous=None,
        refresh=None,
        accepted=False,
        action=None,
        outcome={},
        delta=None,
        estimated_at=sample_time(req.snapshot),
    )


def utc_key(value: str) -> str:
    """Validated UTC strings can include up to nine fractional digits."""
    seconds, _, fraction = value[:-1].partition(".")
    return seconds + fraction.ljust(9, "0")


def sample_time(snapshot: BudgetInput) -> str:
    if snapshot.roomPrices:
        return max((p.sampledAt for p in snapshot.roomPrices), key=utc_key)
    return datetime.now(UTC).isoformat(timespec="seconds").replace("+00:00", "Z")


def legal(snapshot: BudgetInput) -> bool:
    state, rules = snapshot.state, snapshot.plan.constraints
    places = {a.id: a for a in state.attractions}
    names = {places[p].name for day in state.routes for p in day}
    if (
        any(not name or not name.strip() for name in names)
        or names.intersection(rules.avoid)
        or not set(rules.mustVisit) <= names
    ):
        return False
    for day, times in zip(state.routes, snapshot.starts, strict=True):
        fixed = dict(zip(day, times, strict=True))
        if schedule([places[p] for p in day], rules, fixed) != times:
            return False
    return True


def costs(snapshot: BudgetInput, at: str) -> Estimate:
    price = estimate(snapshot)
    parts = {row.category: row.amountCents for row in price.breakdown}
    plan = snapshot.plan
    return Estimate(
        currency="CNY",
        scope="GROUP_TOTAL",
        limitCents=plan.budgetCents,
        totalCents=price.totalCents,
        overBudgetCents=price.overBudgetCents,
        ticketsCents=parts.get("门票费用", 0),
        lodgingCents=parts.get("住宿费用", 0),
        transportCents=parts.get("交通费用", 0),
        mealsCents=parts.get("餐饮费用", 0),
        roomNights=price.roomNights,
        missing=price.missing,
        excluded=["往返大交通", "额外服务费"],
        estimatedAt=at,
        basis=f"成人票 × {plan.people} 人，逐晚房价 × {plan.roomCount} 间，交通和餐饮取同行估算",
    )


def review(state: State) -> dict:
    snapshot = BudgetInput.model_validate(state["snapshot"])
    if not legal(snapshot):
        return {"outcome": NoSolution(type="NO_SOLUTION", reason="no_legal_route").model_dump()}
    quote = costs(snapshot, state["estimated_at"])
    draft = Draft(
        draftVersion=state["version"],
        revisionCount=state["revisions"],
        draftDigest=evidence(snapshot),
        estimate=quote,
        delta=SingleChange.model_validate(state["delta"]) if state["delta"] else None,
    )
    complete = not (quote.overBudgetCents or quote.missing)
    if state["accepted"] or (complete and not state["refresh"]):
        ready = Ready(
            type="READY_TO_SAVE",
            draft=draft,
            reason="within_estimate"
            if not state["accepted"]
            else "price_confirmed"
            if complete
            else "accepted",
        )
        return {"outcome": ready.model_dump()}
    changes: list[SingleChange | None] = []
    reason: WaitReason
    if complete:
        reason = "price_changed"
    elif not quote.overBudgetCents:
        reason = "missing"
    elif state["revisions"] >= 2:
        reason = "limit"
    else:
        previous = Change.model_validate(state["previous"]) if state["previous"] else None
        for change in options(snapshot, previous=previous):
            changes.append(SingleChange.model_validate(change.model_dump()))
        reason = "over_budget" if changes else "no_savings"
    previews = []
    for item in changes or [None]:
        key = digest([state["binding"], draft.draftDigest, item.model_dump() if item else None])
        previews.append(Preview(change=item, previewDigest=key))
    # The ID belongs to LangGraph and is available only after interrupt() persisted.
    return {
        "outcome": {
            "type": "INTERRUPTED",
            "reason": reason,
            "refresh": state["refresh"],
            "draft": draft.model_dump(),
            "options": [p.model_dump() for p in previews],
        }
    }


def command(state: State, waiting: Interrupted, req: ResumeRequest) -> dict:
    """Reject stale mappings before writing anything to the waiting checkpoint."""
    cmd = req.command
    if (
        cmd.interruptId != waiting.interruptId
        or req.graph.baseDraftVersion != waiting.draft.draftVersion
    ):
        raise Conflict
    snapshot = BudgetInput.model_validate(state["snapshot"])
    if isinstance(cmd, Choose):
        if (
            cmd.interactionId in state["consumed"]
            or cmd.evidenceDigest != evidence(snapshot)
            or any(utc_key(p.sampledAt) > utc_key(cmd.checkedAt) for p in snapshot.roomPrices)
        ):
            raise Conflict
        choice = next((o for o in waiting.options if o.previewDigest == cmd.previewDigest), None)
        if choice is None:
            raise Conflict
        return {
            "binding": marker(req),
            "interaction": cmd.interactionId,
            "change": choice.change.model_dump() if choice.change else None,
        }
    fresh = cmd.snapshot
    if (
        cmd.invalidatedInteractionId in state["consumed"]
        or state["refreshes"] >= 2
        or snapshot.plan != fresh.plan
        or snapshot.state.routes != fresh.state.routes
        or snapshot.state.stays != fresh.state.stays
        or snapshot.starts != fresh.starts
        or snapshot.lockedStops != fresh.lockedStops
        or snapshot.lockedNights != fresh.lockedNights
    ):
        raise Conflict
    return {
        "binding": marker(req),
        "interaction": cmd.invalidatedInteractionId,
        "refresh": fresh.model_dump(mode="json"),
        "estimated_at": sample_time(fresh),
    }


def changed_sources(old: BudgetInput, new: BudgetInput) -> list[str]:
    before, after = projection(old), projection(new)
    sources = []
    if before["roomPrices"] != after["roomPrices"]:
        sources.append("nightly_room")
    for field in ("attractions", "hotels", "estimates"):
        if digest(before["state"][field]) != digest(after["state"][field]):
            sources.append(field)
    if any(
        before["state"][k] != after["state"][k] for k in ("forecasts", "weatherSource", "queriedAt")
    ):
        sources.append("weather")
    return sources


def wait(state: State) -> dict:
    return {"action": interrupt(state["outcome"])}


def apply(state: State) -> dict:
    snapshot = BudgetInput.model_validate(state["snapshot"])
    action = state["action"]
    if not action:
        raise Conflict
    result: dict = {"binding": action["binding"], "delta": None, "action": None, "outcome": {}}
    result["consumed"] = [*state["consumed"], action["interaction"]]
    if "refresh" in action:
        result["refreshes"] = state["refreshes"] + 1
        fresh = BudgetInput.model_validate(action["refresh"])
        if evidence(snapshot) != evidence(fresh):
            result.update(
                refresh={
                    "previousDraftVersion": state["version"],
                    "previousTotalCents": state["outcome"]["draft"]["estimate"]["totalCents"],
                    "sources": changed_sources(snapshot, fresh),
                },
                snapshot=action["refresh"],
                version=state["version"] + 1,
                estimated_at=action["estimated_at"],
            )
        return result
    result["refresh"] = None
    if action["change"] is None:
        result["accepted"] = True
        return result
    change = Change.model_validate(action["change"])
    previous = Change.model_validate(state["previous"]) if state["previous"] else None
    updated = apply_change(snapshot, change, previous=previous)
    result.update(
        snapshot=updated.model_dump(mode="json"),
        version=state["version"] + 1,
        revisions=state["revisions"] + 1,
        previous=action["change"],
        delta=action["change"],
    )
    return result


def build(saver: BaseCheckpointSaver):
    graph = StateGraph(State)
    graph.add_node("review", review)
    graph.add_node("wait", wait)
    graph.add_node("apply_choice", apply)
    graph.add_edge(START, "review")
    graph.add_conditional_edges(
        "review", lambda s: "wait" if s["outcome"]["type"] == "INTERRUPTED" else END
    )
    graph.add_edge("wait", "apply_choice")
    graph.add_edge("apply_choice", "review")
    return graph.compile(checkpointer=saver)
