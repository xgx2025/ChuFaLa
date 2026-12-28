"""Java ↔ Python budget-lg-v1 wire types. No graph or persistence dependencies."""

from datetime import date
from typing import Annotated, Literal, Self

from pydantic import Field, model_validator

from chufala_ai.api.advance import (
    Attraction,
    Candidates,
    Forecast,
    Hotel,
    Stays,
    TimedRoutes,
    Times,
    Weather,
    valid_night,
)
from chufala_ai.api.contracts import Contract, Id, Text, Usage
from chufala_ai.api.interactive import (
    Estimate,
    Instant,
    Limit,
    Money,
    RefreshDiff,
    Revisions,
    SingleChange,
    Step,
    TripFields,
    Uuid,
    Version,
    WaitReason,
    Workflow,
    check_wait,
)

Digest = Annotated[str, Field(pattern=r"^[a-f0-9]{64}$")]
Reference = Annotated[str, Field(pattern=r"^[A-Za-z0-9_.:-]{1,128}$")]
Deadline = Annotated[int, Field(ge=1, le=9007199254740991)]


class Protocol(Contract):
    workflowVersion: Workflow
    schemaVersion: Literal[2]
    graphRevision: Literal["budget-pilot-2"]


class GraphCapabilities(Protocol):
    boot: str = Field(pattern=r"^[a-f0-9]{32}$")
    storageReady: bool


class Operation(Protocol):
    taskId: Uuid
    epoch: Version
    operationId: Uuid
    stepId: Step | Literal["Budget"]
    inputDigest: Digest


class GraphRef(Contract):
    graphGeneration: Version
    threadId: Uuid
    expectedCheckpointId: Reference | None
    baseDraftVersion: int = Field(ge=0, le=2147483647)

    @model_validator(mode="after")
    def parent(self) -> Self:
        if (self.expectedCheckpointId is None) != (self.baseDraftVersion == 0):
            raise ValueError("only start has no parent")
        return self


class BudgetPlan(TripFields):
    budgetCents: Limit

    def nights(self) -> range:
        return range(
            (self.checkIn - self.startDate).days + 1, (self.checkOut - self.startDate).days + 1
        )


class BudgetState(Contract):
    attractions: list[Attraction]
    hotels: list[Hotel]
    routes: list[list[Id]]
    stays: list[list[Id]]
    forecasts: list[Forecast]
    queriedAt: str | None
    weatherSource: Literal["和风天气", "高德地图 MCP"]
    estimates: dict[Literal["交通费用", "餐饮费用"], Money] = Field(default_factory=dict)


class StepRequest(Contract):
    operation: Operation
    deadlineEpochMs: Deadline
    plan: BudgetPlan
    state: BudgetState

    @model_validator(mode="after")
    def step_only(self) -> Self:
        if self.operation.stepId == "Budget":
            raise ValueError("use start or resume")
        return self


class RoomPrice(Contract):
    hotelId: Id
    roomId: Id
    date: str = Field(pattern=r"^\d{4}-\d\d-\d\d$")
    priceCents: Money | None
    sampledAt: Instant
    source: Text


class BudgetInput(Contract):
    plan: BudgetPlan
    state: BudgetState
    starts: list[list[Annotated[int, Field(ge=0, lt=1440)]]]
    lockedStops: list[Id]
    lockedNights: list[Annotated[int, Field(ge=1, le=14)]]
    roomPrices: list[RoomPrice]

    @model_validator(mode="after")
    def projection(self) -> Self:
        state = self.state
        stops = {item.id for item in state.attractions}
        hotels = {h.id for h in state.hotels}
        used = [item for day in state.routes for item in day]
        if (
            not 1 <= len(stops) == len(state.attractions) <= 50
            or len(hotels) != len(state.hotels)
            or len(hotels) > 20
            or not len(state.routes) == self.plan.dayNum == len(self.starts)
            or any(
                not 1 <= len(day) == len(times) <= 6
                for day, times in zip(state.routes, self.starts, strict=True)
            )
            or len(set(used)) != len(used)
            or not set(used) <= stops
            or not set(self.lockedStops) <= set(used)
            or not set(self.lockedNights) <= set(self.plan.nights())
            or len(state.stays) != len(self.plan.nights())
            or any(not valid_night(row, hotels) for row in state.stays)
        ):
            raise ValueError("invalid budget snapshot")
        seen: set[tuple[str, str]] = set()
        for price in self.roomPrices:
            key = (price.hotelId, price.date)
            if (
                price.hotelId not in hotels
                or key in seen
                or not self.plan.checkIn <= date.fromisoformat(price.date) < self.plan.checkOut
            ):
                raise ValueError("invalid nightly price")
            seen.add(key)
        if len(seen) != len(hotels) * len(self.plan.nights()):
            raise ValueError("expected each nightly room, including unknown prices")
        return self


class BoundRequest(Contract):
    operation: Operation
    deadlineEpochMs: Deadline
    graph: GraphRef | None

    @model_validator(mode="after")
    def binding(self) -> Self:
        if (self.operation.stepId == "Budget") != (self.graph is not None):
            raise ValueError("incorrect operation binding")
        return self


class InspectRequest(BoundRequest): ...


class StopRequest(BoundRequest): ...


class StartRequest(Contract):
    operation: Operation
    deadlineEpochMs: Deadline
    graph: GraphRef
    snapshot: BudgetInput

    @model_validator(mode="after")
    def first(self) -> Self:
        if self.operation.stepId != "Budget" or self.graph.expectedCheckpointId is not None:
            raise ValueError("start requires a new graph")
        return self


class Choose(Contract):
    kind: Literal["choose"]
    interruptId: Reference
    interactionId: Uuid
    previewDigest: Digest
    checkedAt: Instant
    evidenceDigest: Digest


class Refresh(Contract):
    kind: Literal["refresh"]
    invalidatedInteractionId: Uuid
    interruptId: Reference
    snapshot: BudgetInput


class ResumeRequest(Contract):
    operation: Operation
    deadlineEpochMs: Deadline
    graph: GraphRef
    command: Choose | Refresh = Field(discriminator="kind")

    @model_validator(mode="after")
    def parent(self) -> Self:
        if self.operation.stepId != "Budget" or self.graph.expectedCheckpointId is None:
            raise ValueError("resume requires the accepted parent")
        return self


class Draft(Contract):
    draftVersion: Version
    revisionCount: Revisions
    draftDigest: Digest
    delta: SingleChange | None
    estimate: Estimate

    @model_validator(mode="after")
    def revision(self) -> Self:
        if self.draftVersion <= self.revisionCount or (self.delta and not self.revisionCount):
            raise ValueError("invalid draft")
        return self


class Preview(Contract):
    change: SingleChange | None
    previewDigest: Digest


class Interrupted(Contract):
    type: Literal["INTERRUPTED"]
    draft: Draft
    interruptId: Reference
    reason: WaitReason
    refresh: RefreshDiff | None
    options: list[Preview] = Field(min_length=1, max_length=2)

    @model_validator(mode="after")
    def choices(self) -> Self:
        check_wait(
            self.reason,
            self.draft.estimate,
            self.draft.revisionCount,
            [o.change for o in self.options],
            self.draft.draftVersion,
            self.refresh,
        )
        if self.refresh and self.draft.delta:
            raise ValueError("refresh cannot apply a user choice")
        if len({o.previewDigest for o in self.options}) != len(self.options):
            raise ValueError("duplicate preview")
        return self


class Ready(Contract):
    type: Literal["READY_TO_SAVE"]
    reason: Literal["within_estimate", "accepted", "price_confirmed"]
    draft: Draft

    @model_validator(mode="after")
    def accepted(self) -> Self:
        estimate = self.draft.estimate
        if (self.reason == "accepted") != bool(estimate.missing or estimate.overBudgetCents):
            raise ValueError("inconsistent save reason")
        if (
            self.reason == "price_confirmed"
            and self.draft.draftVersion <= self.draft.revisionCount + 1
        ):
            raise ValueError("no refreshed draft")
        if self.reason != "within_estimate" and self.draft.delta:
            raise ValueError("acceptance cannot change itinerary")
        return self


class NoSolution(Contract):
    type: Literal["NO_SOLUTION"]
    reason: Literal["no_legal_route", "insufficient_candidates"]


class StepDone(Contract):
    type: Literal["STEP_DONE"]
    delta: Candidates | TimedRoutes | Weather | Times | Stays


DELTAS = {
    "FetchCandidates": Candidates,
    "PlanItinerary": TimedRoutes,
    "WeatherInquiry": Weather,
    "DistanceCalculation": Times,
    "RecommendHotel": Stays,
}


class OperationResult(Contract):
    operation: Operation
    graph: GraphRef | None
    checkpointId: Reference | None
    usage: Usage | None
    outcome: StepDone | Interrupted | Ready | NoSolution = Field(discriminator="type")

    @model_validator(mode="after")
    def result(self) -> Self:
        step = self.operation.stepId
        outcome = self.outcome
        if step != "PlanItinerary" and self.usage is not None:
            raise ValueError("unexpected model usage")
        if step != "Budget":
            if (
                self.graph
                or self.checkpointId
                or not (
                    isinstance(outcome, NoSolution)
                    or isinstance(outcome, StepDone)
                    and isinstance(outcome.delta, DELTAS[step])
                )
            ):
                raise ValueError("wrong step result")
            return self
        if (
            not self.graph
            or not self.checkpointId
            or (
                self.graph.expectedCheckpointId == self.checkpointId
                or isinstance(outcome, StepDone)
            )
        ):
            raise ValueError("expected new checkpoint")
        if isinstance(outcome, NoSolution):
            return self
        base = self.graph.baseDraftVersion
        draft = outcome.draft
        if isinstance(outcome, Ready) and outcome.reason != "within_estimate":
            if not base or draft.draftVersion != base:
                raise ValueError("acceptance must keep the waiting draft")
        elif isinstance(outcome, Ready) and base and not draft.delta:
            raise ValueError("refresh must interrupt")
        elif isinstance(outcome, Interrupted) and draft.draftVersion == base and not draft.delta:
            # Same draft, new interruption after a recheck. No revision was applied.
            return self
        elif isinstance(outcome, Interrupted) and bool(outcome.refresh) != bool(
            base and not draft.delta
        ):
            raise ValueError("expected refresh difference")
        elif draft.draftVersion != base + 1 or (not base and draft.delta):
            raise ValueError("invalid draft progression")
        return self


class Inspection(Contract):
    status: Literal["NOT_FOUND", "IN_FLIGHT", "FOUND", "UNKNOWN"]
    operation: Operation
    graph: GraphRef | None
    result: OperationResult | None

    @model_validator(mode="after")
    def match(self) -> Self:
        if (
            (self.operation.stepId == "Budget") != (self.graph is not None)
            or ((self.status == "FOUND") != (self.result is not None))
            or self.result
            and (self.result.operation != self.operation or self.result.graph != self.graph)
        ):
            raise ValueError("mismatched inspection")
        return self


class StopReceipt(Contract):
    operation: Operation
    graph: GraphRef | None
    delivery: Literal["signalled", "not_running"]

    @model_validator(mode="after")
    def binding(self) -> Self:
        if (self.operation.stepId == "Budget") != (self.graph is not None):
            raise ValueError("incorrect stop binding")
        return self


class InternalError(Contract):
    error: Literal[
        "unauthorized",
        "wrong_owner",
        "in_flight",
        "stale_parent",
        "invalid_request",
        "unavailable",
        "deadline",
    ]
