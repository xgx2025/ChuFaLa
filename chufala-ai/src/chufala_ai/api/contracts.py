from datetime import date
from typing import Annotated, Literal, Self

from pydantic import (
    BaseModel,
    ConfigDict,
    Field,
    StringConstraints,
    field_validator,
    model_validator,
)

Id = Annotated[str, StringConstraints(pattern=r"^[0-9]{1,19}$")]
Text = Annotated[str, StringConstraints(pattern=r"\S")]
Cents = Annotated[int, Field(strict=True, ge=0)]


class Contract(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)


class Candidate(Contract):
    id: Id
    name: Text
    address: str | None
    openTime: Text
    tags: str | None
    priceCents: Cents | None


class SelectionRequest(Contract):
    taskId: str = Field(pattern=r"^[A-Za-z0-9_-]{1,64}$")
    destination: Text = Field(max_length=50)
    startDate: date
    dayNum: int = Field(ge=1, le=14)
    people: int = Field(ge=1, le=30)
    budgetCents: Cents = Field(le=9999999900)
    preferences: list[Annotated[Text, Field(max_length=32)]] = Field(max_length=12)
    candidates: list[Candidate] = Field(min_length=1, max_length=50)

    @field_validator("startDate", mode="before")
    @classmethod
    def calendar_day(cls, value: object) -> date:
        if isinstance(value, str) and len(value) == 10:
            day = date.fromisoformat(value)
            if day.isoformat() == value:
                return day
        raise ValueError("expected YYYY-MM-DD")

    @model_validator(mode="after")
    def unique_candidates(self) -> Self:
        if len({item.id for item in self.candidates}) != len(self.candidates):
            raise ValueError("duplicate candidates")
        return self


class Schedule(Contract):
    attractionIds: list[Id] = Field(min_length=1, max_length=6)
    tips: list[str | None] | None = None


class Selection(Contract):
    schedules: list[Schedule] = Field(min_length=1, max_length=14)


class Usage(Contract):
    inputTokens: int | None = Field(ge=0)
    outputTokens: int | None = Field(ge=0)


class SelectionResponse(Selection):
    taskId: str
    model: Literal["deepseek-flash"]
    promptVersion: Literal["attractions-v1"]
    usage: Usage


class ErrorResponse(Contract):
    error: str
