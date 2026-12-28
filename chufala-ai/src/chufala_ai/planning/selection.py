from pydantic import ValidationError

from chufala_ai.api.contracts import Selection, SelectionRequest, SelectionResponse, Usage
from chufala_ai.models.deepseek import DeepSeek, SelectionFailure
from chufala_ai.prompts import attractions_v1


async def select_attractions(
    request: SelectionRequest, model: DeepSeek, usage: Usage, attempt: int
) -> SelectionResponse:
    raw = await model.generate(request, usage, attempt)
    return validated_selection(request, raw, usage)


def validated_selection(request: SelectionRequest, raw: str, usage: Usage) -> SelectionResponse:
    try:
        selection = Selection.model_validate_json(raw)
    except ValidationError as exc:
        raise SelectionFailure("invalid_format") from exc

    if len(selection.schedules) != request.dayNum:
        raise SelectionFailure("day_count")
    allowed = {item.id for item in request.candidates}
    used: set[str] = set()
    for day in selection.schedules:
        tips = day.tips or []
        for item in day.attractionIds:
            if item not in allowed:
                raise SelectionFailure("unknown_id")
            if item in used:
                raise SelectionFailure("duplicate_id")
            used.add(item)
        day.tips = [(tip or "")[:300] for tip in tips[: len(day.attractionIds)]]
        day.tips.extend([""] * (len(day.attractionIds) - len(day.tips)))

    return SelectionResponse(
        taskId=request.taskId,
        schedules=selection.schedules,
        model="deepseek-flash",
        promptVersion=attractions_v1.VERSION,
        usage=usage,
    )
