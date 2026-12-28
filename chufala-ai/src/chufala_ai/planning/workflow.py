"""One edge per HTTP request. Only Java may commit a transition or retry a step."""

import asyncio
import time
from datetime import timedelta

from pydantic import ValidationError

from chufala_ai.api.advance import (
    Advance,
    Advanced,
    Amount,
    Budget,
    Candidates,
    Hotel,
    TimedRoutes,
    Times,
    Weather,
    WeatherDay,
)
from chufala_ai.api.budget_protocol import BudgetInput, StepRequest
from chufala_ai.api.contracts import Candidate, SelectionRequest, Usage
from chufala_ai.models.deepseek import DeepSeek, SelectionFailure
from chufala_ai.planning.selection import select_attractions
from chufala_ai.planning.timetable import HOURS, arrange, nearby_stays, schedule


def next_slot(hours: str | None, earliest: int = 0) -> int | None:
    if not hours or any(word in hours for word in ("闭", "暂停", "不开放")):
        return None
    if "全天" in hours or "24小时" in hours:
        return earliest
    for match in HOURS.finditer(hours):
        h, m, end_h, end_m = map(int, match.groups())
        start = max(earliest, h * 60 + m)
        if start < end_h * 60 + end_m <= 1440:
            return start
    return None


def candidates(req: Advance | StepRequest) -> Candidates:
    def score(text: str) -> int:
        return sum(p[:2] in text for p in req.plan.preferences)

    places = [
        a
        for a in req.state.attractions
        if (a.name or "").strip() and next_slot(a.openTime) is not None
    ]
    places.sort(key=lambda a: -score((a.name or "") + (a.tags or "")))
    rules = req.plan.constraints
    places = [a for a in places if a.name not in rules.avoid]
    places.sort(key=lambda a: a.name not in rules.mustVisit)
    hotels = [h for h in req.state.hotels if (h.name or "").strip()]
    hotels.sort(key=lambda h: not score(h.name or ""))
    return Candidates(
        attractionIds=[a.id for a in places[:50]], hotelIds=[h.id for h in hotels[:20]]
    )


def selection_input(req: Advance | StepRequest) -> SelectionRequest:
    places = {a.id: a for a in req.state.attractions}
    if len(places) < req.plan.dayNum:
        raise SelectionFailure("insufficient_attractions")
    return SelectionRequest(
        taskId=req.taskId if isinstance(req, Advance) else req.operation.taskId,
        **req.plan.model_dump(
            mode="json", exclude={"checkIn", "checkOut", "roomCount", "constraints"}
        ),
        candidates=[
            Candidate.model_validate(
                a.model_dump(exclude={"position", "rating", "duration", "setting"})
            )
            for a in places.values()
        ],
    )


async def routes(req: Advance, model: DeepSeek, usage: Usage) -> TimedRoutes:
    selection = selection_input(req)
    check_deadline(req)
    result = await select_attractions(selection, model, usage, req.attempt)
    return arrange(req, result.schedules)


def weather(req: Advance | StepRequest) -> Weather:
    available = {}
    for cast in req.state.forecasts:
        if cast.dayweather.strip() and cast.daytemp.strip() and cast.nighttemp.strip():
            available.setdefault(cast.date, cast)
    days = []
    for index in range(req.plan.dayNum):
        date = (req.plan.startDate + timedelta(days=index)).isoformat()
        cast = available.get(date)
        days.append(
            WeatherDay(
                date=date,
                weather=cast.dayweather if cast else "暂无预报",
                temperature=f"{cast.nighttemp}～{cast.daytemp}℃" if cast else None,
            )
        )
    return Weather(source=req.state.weatherSource, queriedAt=req.state.queriedAt or "", days=days)


def budget(req: Advance) -> Budget:
    """The v2 workflow may replace hotels before saving."""
    return _calculate(req, adjust_hotels=True)


def estimate(req: Advance | BudgetInput) -> Budget:
    """Price the given itinerary without changing its first choices."""
    return _calculate(req, adjust_hotels=False)


def nightly_prices(req: Advance | BudgetInput) -> dict[tuple[int, str], int | None]:
    if isinstance(req, BudgetInput):
        dates = {
            (req.plan.startDate + timedelta(days=n - 1)).isoformat(): n for n in req.plan.nights()
        }
        return {(dates[p.date], p.hotelId): p.priceCents for p in req.roomPrices}
    return {(n, h.id): h.priceCents for n in req.plan.nights() for h in req.state.hotels}


def _calculate(req: Advance | BudgetInput, *, adjust_hotels: bool) -> Budget:
    plan = req.plan
    places = {a.id: a for a in req.state.attractions}
    hotels = {h.id: h for h in req.state.hotels}
    selected = [list(options) for options in req.state.stays]
    missing = []
    tickets = 0
    for day, route in enumerate(req.state.routes, 1):
        for item in route:
            place = places[item]
            if place.priceCents is None:
                missing.append(f"第{day}天门票 {place.name}")
            else:
                tickets += place.priceCents * plan.people
    costs = {}
    if tickets or not missing:
        costs["门票费用"] = tickets
    nights = plan.nights()
    rates = nightly_prices(req)
    if not nights:
        costs["住宿费用"] = 0
    for day, options in zip(nights, selected, strict=True):
        price = rates[day, options[0]] if options else None
        if price is None:
            missing.append(f"第{day}晚房价")
        else:
            costs["住宿费用"] = costs.get("住宿费用", 0) + price * plan.roomCount
    for category, amount in req.state.estimates.items():
        if category in ("交通费用", "餐饮费用"):
            costs[category] = amount
    missing.extend(c for c in ("交通费用", "餐饮费用") if c not in costs)
    total = sum(costs.values())
    adjusted = False
    priced: list[Hotel] = [h for h in hotels.values() if h.priceCents is not None]
    if adjust_hotels and total > plan.budgetCents and priced:
        cheapest = min(priced, key=lambda h: h.priceCents or 0)
        for index, options in enumerate(selected):
            price = hotels[options[0]].priceCents if options else None
            if price is None or price <= (cheapest.priceCents or 0):
                continue
            savings = (price - (cheapest.priceCents or 0)) * plan.roomCount
            selected[index] = [cheapest.id]
            adjusted = True
            costs["住宿费用"] -= savings
            total -= savings
            if total <= plan.budgetCents:
                break
    over = max(total - plan.budgetCents, 0)
    return Budget(
        totalCents=total,
        overBudgetCents=over,
        missing=missing,
        stays=selected,
        roomNights=len(nights) * plan.roomCount,
        hotelAdjusted=adjusted,
        suggestion="可提高预算或缩短住宿" if over and adjust_hotels else "",
        breakdown=[Amount(category=k, amountCents=v) for k, v in costs.items()],
    )


def check_deadline(req: Advance) -> float:
    remaining = req.deadlineEpochMs / 1000 - time.time()
    task = asyncio.current_task()
    if remaining <= 0 or (task and task.cancelling()):
        raise SelectionFailure("deadline", 504)
    return min(75.0, remaining)


async def advance(req: Advance, model: DeepSeek, usage: Usage) -> Advanced:
    def result(next_step, stage, delta, called=False) -> Advanced:
        check_deadline(req)
        return Advanced(
            **req.model_dump(exclude={"plan", "state", "deadlineEpochMs"}),
            nextStep=next_step,
            stage=stage,
            state=delta,
            usage=usage if called else None,
        )

    try:
        async with asyncio.timeout(check_deadline(req)):
            match req.stepId:
                case "FetchCandidates":
                    return result("PlanItinerary", "candidates", candidates(req))
                case "PlanItinerary":
                    return result("WeatherInquiry", "routes", await routes(req, model, usage), True)
                case "WeatherInquiry":
                    return result("DistanceCalculation", "logistics", weather(req))
                case "DistanceCalculation":
                    places = {a.id: a for a in req.state.attractions}
                    starts = [
                        schedule([places[i] for i in row], req.plan.constraints) or []
                        for row in req.state.routes
                    ]
                    return result("RecommendHotel", "logistics", Times(starts=starts))
                case "RecommendHotel":
                    return result("CalculateBudget", "stays", nearby_stays(req))
                case "CalculateBudget":
                    return result("Save", "budget", budget(req))
    except TimeoutError as exc:
        raise SelectionFailure("deadline", 504) from exc
    except ValidationError as exc:
        raise SelectionFailure("invalid_format") from exc
