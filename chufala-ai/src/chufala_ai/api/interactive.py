"""Browser ↔ Java contracts only. No endpoints or scheduling policy are installed here."""

from datetime import date, datetime, timedelta
from decimal import Decimal
from typing import Annotated, Literal, Self

from pydantic import AfterValidator, Field, StrictBool, field_validator, model_validator

from chufala_ai.api.advance import Constraints
from chufala_ai.api.contracts import Contract, Id, SelectionRequest, Text

Uuid = Annotated[str, Field(pattern=r"^[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}$")]


def utc_time(value: str) -> str:
    datetime.fromisoformat(value)
    return value


Instant = Annotated[
    str,
    Field(pattern=r"^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\.[0-9]{1,9})?Z$"),
    AfterValidator(utc_time),
]
Sequence = Annotated[str, Field(pattern=r"^(0|[1-9][0-9]{0,18})$")]
Workflow = Literal["budget-lg-v1"]
Money = Annotated[int, Field(ge=0, le=9007199254740991)]
Limit = Annotated[int, Field(ge=0, le=9999999900)]
Version = Annotated[int, Field(ge=1, le=2147483647)]
Revisions = Annotated[int, Field(ge=0, le=2)]
Status = Literal[
    "QUEUED",
    "RUNNING",
    "WAITING_CHOICE",
    "WAITING_FINAL",
    "SAVING",
    "RECONCILING",
    "COMPLETED",
    "FAILED",
    "CANCELLED",
    "EXPIRED",
]
Step = Literal[
    "FetchCandidates", "PlanItinerary", "WeatherInquiry", "DistanceCalculation", "RecommendHotel"
]
WaitReason = Literal["over_budget", "limit", "no_savings", "missing", "price_changed"]
Confirmed = Annotated[StrictBool, Field(json_schema_extra={"const": True})]


class Rules(Constraints):
    mustVisit: list[Annotated[Text, Field(max_length=50)]] = Field(
        default_factory=list, max_length=12
    )
    avoid: list[Annotated[Text, Field(max_length=50)]] = Field(default_factory=list, max_length=12)

    @model_validator(mode="after")
    def consistent(self) -> Self:
        if {s.strip() for s in self.avoid} & {s.strip() for s in self.mustVisit} or (
            self.maxWalkKm is not None and self.transport != "步行"
        ):
            raise ValueError("conflicting constraints")
        return self


class TripFields(Contract):
    destination: Text = Field(max_length=50)
    startDate: date
    dayNum: int = Field(ge=1, le=14)
    people: int = Field(ge=1, le=30)
    roomCount: int = Field(ge=1, le=30)
    preferences: list[Annotated[Text, Field(max_length=32)]] = Field(max_length=12)
    constraints: Rules = Field(default_factory=Rules)
    checkIn: date
    checkOut: date

    @field_validator("startDate", "checkIn", "checkOut", mode="before")
    @classmethod
    def day(cls, value: object) -> date:
        return SelectionRequest.calendar_day(value)

    @model_validator(mode="after")
    def bounds(self) -> Self:
        if self.roomCount > self.people or not (
            self.startDate
            <= self.checkIn
            <= self.checkOut
            < self.startDate + timedelta(days=self.dayNum)
        ):
            raise ValueError("invalid stay")
        return self


class Form(TripFields):
    budget: float = Field(ge=0, le=99999999, multiple_of=0.01, allow_inf_nan=False)

    @field_validator("budget")
    @classmethod
    def precision(cls, value: float) -> float:
        if Decimal(str(value)) * 100 % 1:
            raise ValueError("expected whole cents")
        return value


class CreatePlan(Contract):
    requestId: Uuid
    plan: Form
    budgetConfirmed: Confirmed

    @field_validator("budgetConfirmed")
    @classmethod
    def explicit(cls, value: bool) -> bool:
        if not value:
            raise ValueError("confirm group total")
        return value


class Decision(Contract):
    requestId: Uuid
    interactionId: Uuid
    baseDraftVersion: Version
    optionId: Uuid
    confirmed: Confirmed

    @field_validator("confirmed")
    @classmethod
    def explicit(cls, value: bool) -> bool:
        if not value:
            raise ValueError("confirm decision")
        return value


class Estimate(Contract):
    currency: Literal["CNY"]
    scope: Literal["GROUP_TOTAL"]
    limitCents: Limit
    totalCents: Money
    overBudgetCents: Money
    # Known subtotals only. A zero subtotal never removes an entry from missing.
    ticketsCents: Money
    lodgingCents: Money
    transportCents: Money
    mealsCents: Money
    roomNights: int = Field(ge=0, le=390)
    missing: list[Text]
    excluded: list[Text] = Field(min_length=1)
    estimatedAt: Instant
    basis: Text

    @model_validator(mode="after")
    def totals(self) -> Self:
        if self.totalCents != (
            self.ticketsCents + self.lodgingCents + self.transportCents + self.mealsCents
        ) or self.overBudgetCents != max(0, self.totalCents - self.limitCents):
            raise ValueError("inconsistent estimate")
        return self


class SingleChange(Contract):
    direction: Literal["lodging", "tickets"]
    day: int = Field(ge=1, le=14)
    before: Id
    after: Id
    savingsCents: Money = Field(gt=0)

    @model_validator(mode="after")
    def different(self) -> Self:
        if self.before == self.after:
            raise ValueError("unchanged candidate")
        return self


class RefreshDiff(Contract):
    """Changed evidence, independent of any user-requested itinerary change."""

    previousDraftVersion: Version
    previousTotalCents: Money
    sources: list[Literal["nightly_room", "attractions", "hotels", "estimates", "weather"]] = Field(
        min_length=1, max_length=5
    )

    @model_validator(mode="after")
    def distinct(self) -> Self:
        if len(set(self.sources)) != len(self.sources):
            raise ValueError("duplicate refresh source")
        return self


def check_wait(
    reason: WaitReason,
    estimate: Estimate,
    revisions: int,
    changes: list[SingleChange | None],
    version: int,
    refresh: RefreshDiff | None,
) -> None:
    if refresh and (
        refresh.previousDraftVersion != version - 1 or refresh.previousDraftVersion <= revisions
    ):
        raise ValueError("wrong refresh base")
    if reason == "over_budget":
        if (
            not estimate.overBudgetCents
            or revisions >= 2
            or not 1 <= len(changes) <= 2
            or len({c.direction for c in changes if c}) != len(changes)
            or any(c and c.savingsCents > estimate.totalCents for c in changes)
        ):
            raise ValueError("invalid choices")
        return
    expected = (
        ("limit" if revisions == 2 else "no_savings")
        if estimate.overBudgetCents
        else ("missing" if estimate.missing else "price_changed" if refresh else None)
    )
    if reason != expected or changes != [None]:
        raise ValueError("expected explicit acceptance only")


class Option(Contract):
    optionId: Uuid
    change: SingleChange | None
    estimatedCents: Money
    description: Text


class Capabilities(Contract):
    canCreate: bool
    canResume: bool
    currency: Literal["CNY"]
    scope: Literal["GROUP_TOTAL"]
    maxBudgetCents: Limit
    maxRevisions: Literal[2]
    savePolicy: Literal["AUTO_IF_COMPLETE_WITHIN_LIMIT_EXCEPT_REFRESH"]


class Created(Contract):
    taskId: Uuid
    workflowVersion: Workflow
    status: Literal["QUEUED"]
    eventSeq: Sequence


class Accepted(Contract):
    taskId: Uuid
    operationId: Uuid
    baseDraftVersion: Version
    status: Literal["QUEUED"]
    eventSeq: Sequence


class Cancelled(Contract):
    taskId: Uuid
    status: Literal["CANCELLED"]
    eventSeq: Sequence


class TaskSummary(Contract):
    taskId: Uuid
    destination: Text
    updatedAt: Instant
    status: Status
    expiresAt: Instant | None


class TaskList(Contract):
    items: list[TaskSummary]
    nextCursor: Text | None


class Snapshot(Contract):
    taskId: Uuid
    workflowVersion: Workflow
    status: Status
    stage: Step | Literal["Budget", "Save"]
    eventSeq: Sequence
    draftVersion: int = Field(ge=0, le=2147483647)
    revisionCount: Revisions
    maxRevisions: Literal[2]
    actions: list[Literal["decide", "cancel"]]
    expiresAt: Instant | None
    interactionId: Uuid | None
    reason: WaitReason | None
    refresh: RefreshDiff | None
    estimate: Estimate | None
    options: list[Option] = Field(max_length=2)
    planId: Id | None
    version: Version | None

    @model_validator(mode="after")
    def coherent(self) -> Self:
        waiting = self.status in ("WAITING_CHOICE", "WAITING_FINAL")
        completed = self.status == "COMPLETED"
        if (self.planId is not None) != completed or (self.version is not None) != completed:
            raise ValueError("formal history belongs to completed tasks")
        if (waiting or completed or self.revisionCount) and self.draftVersion <= self.revisionCount:
            raise ValueError("missing draft")
        allowed = (
            ["decide", "cancel"]
            if waiting
            else ["cancel"]
            if self.status in ("QUEUED", "RUNNING")
            else []
        )
        if self.actions != allowed:
            raise ValueError("wrong actions")
        if not waiting:
            if any(
                [
                    self.expiresAt,
                    self.interactionId,
                    self.reason,
                    self.refresh,
                    self.estimate,
                    self.options,
                ]
            ):
                raise ValueError("not waiting")
            return self
        if not (
            self.stage == "Budget"
            and self.interactionId
            and self.expiresAt
            and self.reason
            and self.estimate
            and (self.status == "WAITING_CHOICE") == (self.reason == "over_budget")
        ):
            raise ValueError("incomplete waiting snapshot")
        check_wait(
            self.reason,
            self.estimate,
            self.revisionCount,
            [o.change for o in self.options],
            self.draftVersion,
            self.refresh,
        )
        if len({o.optionId for o in self.options}) != len(self.options) or any(
            o.estimatedCents
            != self.estimate.totalCents - (o.change.savingsCents if o.change else 0)
            for o in self.options
        ):
            raise ValueError("inconsistent options")
        return self


class Success[T](Contract):
    code: int = Field(ge=0, le=0, json_schema_extra={"const": 0})
    message: str | None
    data: T


class CapabilitiesResult(Success[Capabilities]): ...


class CreatedResult(Success[Created]): ...


class AcceptedResult(Success[Accepted]): ...


class CancelledResult(Success[Cancelled]): ...


class ListResult(Success[TaskList]): ...


class SnapshotResult(Success[Snapshot]): ...


class PlanEvent(Contract):
    """SSE id is data.eventSeq. Each data frame carries a complete Java snapshot."""

    event: Literal[
        "snapshot",
        "progress",
        "choice_required",
        "decision_accepted",
        "complete",
        "failed",
        "cancelled",
        "expired",
    ]
    data: Snapshot

    @model_validator(mode="after")
    def event_status(self) -> Self:
        expected = {
            "progress": ("QUEUED", "RUNNING", "SAVING", "RECONCILING"),
            "choice_required": ("WAITING_CHOICE", "WAITING_FINAL"),
            "decision_accepted": ("QUEUED",),
            "complete": ("COMPLETED",),
            "failed": ("FAILED",),
            "cancelled": ("CANCELLED",),
            "expired": ("EXPIRED",),
        }
        if self.event != "snapshot" and self.data.status not in expected[self.event]:
            raise ValueError("event does not match snapshot")
        return self


class Failure(Contract):
    reason: Literal[
        "unauthorized",
        "not_allowed",
        "not_found",
        "request_conflict",
        "stale_draft",
        "stale_interaction",
        "invalid_option",
        "saving",
        "active_task",
        "expired",
        "invalid_request",
        "unavailable",
    ]
    status: Status | None


class PlanError(Contract):
    code: Literal[401, 403, 404, 409, 410, 422, 503]
    message: Text
    data: Failure

    @model_validator(mode="after")
    def check_code(self) -> Self:
        expected = {
            "unauthorized": 401,
            "not_allowed": 403,
            "not_found": 404,
            "expired": 410,
            "invalid_request": 422,
            "unavailable": 503,
        }.get(self.data.reason, 409)
        if self.code != expected or (self.data.status is not None and self.code != 409):
            raise ValueError("incorrect error code or leaked status")
        return self
