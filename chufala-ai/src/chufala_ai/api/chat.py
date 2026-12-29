"""Chat v1. Only Java may select the model, attach pictures and grant tools."""

from typing import Any, Literal

from pydantic import BaseModel, ConfigDict, Field, model_validator


class Contract(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)


class ChatExecution(Contract):
    messageId: str = Field(pattern=r"^[0-9]{1,19}$")
    attempt: int = Field(ge=1, le=2)
    grant: str = Field(pattern=r"^[a-f0-9-]{36}$")


class Turn(Contract):
    role: Literal["user", "assistant"]
    content: str = Field(max_length=4000)


class Function(Contract):
    name: str = Field(pattern=r"^[A-Za-z0-9_]{1,64}$")
    description: str
    parameters: dict[str, Any]


class Chat(ChatExecution):
    model: Literal["qwen", "deepseek", "doubao"]
    deadlineMs: int
    question: str = Field(min_length=1, max_length=4000)
    tripContext: str = Field(max_length=32000)
    summary: str = Field(max_length=2000)
    history: list[Turn] = Field(max_length=14)
    images: list[str] = Field(max_length=3)
    tools: list[Function] = Field(max_length=16)

    @model_validator(mode="after")
    def validate_context(self):
        if bool(self.images) != (self.model == "doubao") or len(set(self.images)) != len(
            self.images
        ):
            raise ValueError("image policy")
        if any(not url.startswith("https://") or len(url) > 4096 for url in self.images):
            raise ValueError("image url")
        if len(self.history) % 2 or any(
            turn.role != ("assistant" if i % 2 else "user") for i, turn in enumerate(self.history)
        ):
            raise ValueError("unpaired history")
        return self


class ToolCall(Contract):
    toolCallId: str = Field(pattern=r"^[a-zA-Z0-9_-]{1,96}$")
    name: str
    arguments: dict[str, Any]


class ToolResult(ChatExecution):
    toolCallId: str
    result: str = Field(max_length=100000)


Topic = Literal[
    "ROUTE",
    "TRANSIT",
    "TIME",
    "BUDGET",
    "LODGING",
    "SIGHTS",
    "WEATHER",
    "FOOD",
    "PACKING",
    "TICKETS",
]


class Thinking(Contract):
    topics: list[Topic] = Field(max_length=3)
    elapsedMs: int | None = Field(default=None, ge=0, le=300000)
    summary: str | None = Field(default=None, min_length=1, max_length=150)


class KnowledgeHit(Contract):
    status: Literal["done"] = "done"
    attraction: str = Field(min_length=2, max_length=40)
    topic: str = Field(min_length=1, max_length=12)
    source: str = Field(min_length=2, max_length=80)


class Event(ChatExecution):
    sequence: int = Field(ge=1)
    type: Literal["delta", "toolCall", "knowledge", "thinking", "complete", "failed"]
    payload: str | ToolCall | Thinking | KnowledgeHit
