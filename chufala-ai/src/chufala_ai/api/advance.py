"""A step accepts only the projection it needs, and returns a typed state delta."""

from datetime import date, timedelta
from typing import Annotated, Literal, Self

from pydantic import Field, field_validator, model_validator

from chufala_ai.api.contracts import Cents, Contract, Id, Schedule, SelectionRequest, Text, Usage

Step = Literal[
    "FetchCandidates",
    "PlanItinerary",
    "WeatherInquiry",
    "DistanceCalculation",
    "RecommendHotel",
    "CalculateBudget",
]


class Execution(Contract):
    taskId: str = Field(pattern=r"^[A-Za-z0-9_-]{1,64}$")
    attempt: int = Field(ge=1, le=3)


class StepKey(Execution):
    workflowVersion: Literal["python-v1", "python-v2"]
    schemaVersion: Literal[1]
    stepId: Step


class Constraints(Contract):
    pace: Literal["标准", "轻松", "紧凑"] = "标准"
    group: Literal["普通", "亲子", "长者"] = "普通"
    transport: Literal["公交", "步行", "驾车"] = "公交"
    maxWalkKm: float | None = Field(default=None, gt=0, le=100)
    mustVisit: list[Text] = Field(default_factory=list, max_length=12)
    avoid: list[Text] = Field(default_factory=list, max_length=12)
    continuousStay: bool = False


class Plan(Contract):
    constraints: Constraints = Field(default_factory=Constraints)
    destination: Text = Field(max_length=50)
    startDate: date
    dayNum: int = Field(ge=1, le=14)
    people: int = Field(ge=1, le=30)
    budgetCents: Cents = Field(le=9999999900)
    preferences: list[Annotated[Text, Field(max_length=32)]] = Field(max_length=12)
    roomCount: int = Field(ge=1, le=30)
    checkIn: date
    checkOut: date

    @field_validator("startDate", "checkIn", "checkOut", mode="before")
    @classmethod
    def calendar_day(cls, value: object) -> date:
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

    def nights(self) -> range:
        return range(
            (self.checkIn - self.startDate).days + 1, (self.checkOut - self.startDate).days + 1
        )


class Attraction(Contract):
    rating: str | None = None
    duration: int = Field(default=60, ge=1, le=720)
    setting: Literal["indoor", "outdoor", "unknown"] = "unknown"
    id: Id
    name: str | None
    address: str | None
    openTime: str | None
    tags: str | None
    priceCents: Cents | None
    position: list[float] | None = Field(min_length=2, max_length=2)


class Hotel(Contract):
    position: list[float] | None = Field(default=None, min_length=2, max_length=2)
    id: Id
    name: str | None
    priceCents: Cents | None
    rating: str | None


class Forecast(Contract):
    date: str
    dayweather: str
    daytemp: str
    nighttemp: str


class State(Contract):
    estimates: dict[str, Cents] = Field(default_factory=dict)
    attractions: list[Attraction]
    hotels: list[Hotel]
    routes: list[list[Id]]
    stays: list[list[Id]]
    forecasts: list[Forecast]
    queriedAt: str | None


class Advance(StepKey):
    deadlineEpochMs: int
    plan: Plan
    state: State

    @model_validator(mode="after")
    def checkpoint(self) -> Self:
        state = self.state
        ids = {a.id for a in state.attractions}
        hotels = {h.id for h in state.hotels}
        if len(ids) != len(state.attractions) or len(hotels) != len(state.hotels):
            raise ValueError("duplicate candidate")
        if self.stepId == "FetchCandidates":
            return self
        if len(ids) > 50 or len(hotels) > 20:
            raise ValueError("invalid snapshot")
        if self.stepId != "PlanItinerary":
            used = [item for day in state.routes for item in day]
            if (
                len(state.routes) != self.plan.dayNum
                or any(not 1 <= len(day) <= 6 for day in state.routes)
                or len(set(used)) != len(used)
                or not set(used) <= ids
            ):
                raise ValueError("invalid routes")
        if self.stepId == "WeatherInquiry" and not state.queriedAt:
            raise ValueError("missing query time")
        if self.stepId == "CalculateBudget" and (
            len(state.stays) != len(self.plan.nights())
            or any(not valid_night(options, hotels) for options in state.stays)
        ):
            raise ValueError("invalid stays")
        return self


def valid_night(options: list[str], allowed: set[str]) -> bool:
    if not allowed:
        return not options
    return 1 <= len(options) <= 5 and len(set(options)) == len(options) and set(options) <= allowed


class Candidates(Contract):
    attractionIds: list[Id]
    hotelIds: list[Id]


class Routes(Contract):
    schedules: list[Schedule]


class TimedRoutes(Routes):
    repairs: list[int]
    conflictDay: int | None = None


class WeatherDay(Contract):
    date: str
    weather: str
    temperature: str | None


class Weather(Contract):
    source: Literal["高德地图 MCP"]
    queriedAt: str
    days: list[WeatherDay]


class Leg(Contract):
    distance: str
    drivingTime: str | None


class Distances(Contract):
    method: Literal["haversine-10kmh"]
    legs: list[list[Leg]]


class Times(Contract):
    starts: list[list[int]]


class Stays(Contract):
    stays: list[list[Id]]
    missing: bool


class Amount(Contract):
    category: str
    amountCents: Cents


class Budget(Contract):
    breakdown: list[Amount]
    totalCents: Cents
    overBudgetCents: Cents
    missing: list[str]
    roomNights: int
    hotelAdjusted: bool
    stays: list[list[Id]]
    suggestion: str


class Advanced(StepKey):
    nextStep: Step | Literal["Save"]
    stage: Literal["candidates", "routes", "logistics", "stays", "budget"]
    state: Candidates | TimedRoutes | Routes | Weather | Times | Distances | Stays | Budget
    usage: Usage | None
