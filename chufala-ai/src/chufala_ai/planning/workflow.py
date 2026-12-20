"""One edge per HTTP request. Only Java may commit a transition or retry a step."""

import asyncio
import json
import math
import time
from datetime import timedelta
from decimal import ROUND_HALF_UP, Decimal

from pydantic import ValidationError

from chufala_ai.api.advance import (
    Advance,
    Advanced,
    Amount,
    Budget,
    Candidates,
    Distances,
    Hotel,
    Leg,
    Routes,
    Stays,
    Times,
    Weather,
    WeatherDay,
    valid_night,
)
from chufala_ai.api.contracts import Candidate, Contract, Id, SelectionRequest, Usage
from chufala_ai.models.deepseek import DeepSeek, SelectionFailure
from chufala_ai.planning.selection import select_attractions
from chufala_ai.planning.timetable import HOURS, arrange, distance, nearby_stays, schedule
from chufala_ai.prompts import planning_v1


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


def candidates(req: Advance) -> Candidates:
    def score(text: str) -> int:
        return sum(p[:2] in text for p in req.plan.preferences)

    places = [
        a
        for a in req.state.attractions
        if (a.name or "").strip() and next_slot(a.openTime) is not None
    ]
    places.sort(key=lambda a: -score((a.name or "") + (a.tags or "")))
    if req.workflowVersion == "python-v2":
        rules = req.plan.constraints
        places = [a for a in places if a.name not in rules.avoid]
        places.sort(key=lambda a: a.name not in rules.mustVisit)
    hotels = [h for h in req.state.hotels if (h.name or "").strip()]
    hotels.sort(key=lambda h: not score(h.name or ""))
    return Candidates(
        attractionIds=[a.id for a in places[:50]], hotelIds=[h.id for h in hotels[:20]]
    )


async def routes(req: Advance, model: DeepSeek, usage: Usage) -> Routes:
    places = {a.id: a for a in req.state.attractions}
    if len(places) < req.plan.dayNum:
        raise SelectionFailure("insufficient_attractions")
    selection = SelectionRequest(
        taskId=req.taskId,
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
    check_deadline(req)
    result = await select_attractions(selection, model, usage)
    if req.workflowVersion == "python-v2":
        return arrange(req, result.schedules)
    for day in result.schedules:
        earliest = 0
        for item in day.attractionIds:
            slot = next_slot(places[item].openTime, earliest)
            if slot is None:
                raise SelectionFailure("opening_hours")
            earliest = slot
    return Routes(schedules=result.schedules)


def weather(req: Advance) -> Weather:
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
    return Weather(source="高德地图 MCP", queriedAt=req.state.queriedAt or "", days=days)


def leg(origin: list[float] | None, destination: list[float] | None) -> Leg:
    km = distance(origin, destination)
    if km is None:
        return Leg(distance="暂无坐标", drivingTime=None)
    hours, minutes = divmod(max(1, math.floor(km * 6 + 0.5)), 60)
    duration = (f"{hours}小时" if hours else "") + (f"{minutes}分钟" if minutes else "")
    rounded = Decimal(str(km)).quantize(Decimal("0.01"), rounding=ROUND_HALF_UP)
    return Leg(distance=f"{rounded}km（直线估算）", drivingTime=duration)


def distances(req: Advance) -> Distances:
    positions = {a.id: a.position for a in req.state.attractions}
    return Distances(
        method="haversine-10kmh",
        legs=[
            [leg(positions[day[i - 1]], positions[day[i]]) for i in range(1, len(day))]
            for day in req.state.routes
        ],
    )


class Night(Contract):
    ids: list[Id]
    reasons: list[str] | None = None


class Recommendations(Contract):
    dailyHotels: list[Night]


class Estimate(Contract):
    category: str | None = None
    amountCents: int | None = None


class Estimates(Contract):
    budgetList: list[Estimate | None] | None = None


def itinerary(req: Advance) -> dict[str, object]:
    names = {a.id: a.name for a in req.state.attractions}
    return {
        "destination": req.plan.destination,
        "people": req.plan.people,
        "routes": [[names[item] for item in day] for day in req.state.routes],
    }


async def stays(req: Advance, model: DeepSeek, usage: Usage) -> Stays:
    nights = list(req.plan.nights())
    ids = {h.id for h in req.state.hotels}
    if not nights or not ids:
        return Stays(stays=[[] for _ in nights], missing=bool(nights))
    data = dict(
        itinerary(req),
        nights=nights,
        roomCount=req.plan.roomCount,
        budgetCents=req.plan.budgetCents,
        preferences=req.plan.preferences,
        hotels=[h.model_dump(exclude={"position"}) for h in req.state.hotels],
    )
    check_deadline(req)
    raw = await model.complete(planning_v1.HOTELS, json.dumps(data, ensure_ascii=False), usage)
    options = Recommendations.model_validate_json(raw).dailyHotels
    if len(options) != len(nights) or any(not valid_night(n.ids, ids) for n in options):
        raise SelectionFailure("invalid_hotels")
    return Stays(stays=[n.ids for n in options], missing=False)


def budget(req: Advance, estimates: Estimates) -> Budget:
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
    if not nights:
        costs["住宿费用"] = 0
    for day, options in zip(nights, selected, strict=True):
        price = hotels[options[0]].priceCents if options else None
        if price is None:
            missing.append(f"第{day}晚房价")
        else:
            costs["住宿费用"] = costs.get("住宿费用", 0) + price * plan.roomCount
    for item in estimates.budgetList or []:
        if (
            item
            and item.category in ("交通费用", "餐饮费用")
            and item.amountCents is not None
            and item.amountCents >= 0
        ):
            costs.setdefault(item.category, item.amountCents)
    missing.extend(c for c in ("交通费用", "餐饮费用") if c not in costs)
    total = sum(costs.values())
    adjusted = False
    priced: list[Hotel] = [h for h in hotels.values() if h.priceCents is not None]
    if total > plan.budgetCents and priced:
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
        suggestion="可提高预算或缩短住宿" if over else "",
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
                    if req.workflowVersion == "python-v2":
                        places = {a.id: a for a in req.state.attractions}
                        starts = [
                            schedule([places[i] for i in row], req.plan.constraints) or []
                            for row in req.state.routes
                        ]
                        return result("RecommendHotel", "logistics", Times(starts=starts))
                    return result("RecommendHotel", "logistics", distances(req))
                case "RecommendHotel":
                    if req.workflowVersion == "python-v2":
                        return result("CalculateBudget", "stays", nearby_stays(req))
                    choices = await stays(req, model, usage)
                    return result(
                        "CalculateBudget",
                        "stays",
                        choices,
                        bool(choices.stays and not choices.missing),
                    )
                case "CalculateBudget":
                    if req.workflowVersion == "python-v2":
                        return result(
                            "Save",
                            "budget",
                            budget(
                                req,
                                Estimates(
                                    budgetList=[
                                        Estimate(category=k, amountCents=v)
                                        for k, v in req.state.estimates.items()
                                    ]
                                ),
                            ),
                        )
                    raw = await model.complete(
                        planning_v1.BUDGET, json.dumps(itinerary(req), ensure_ascii=False), usage
                    )
                    return result(
                        "Save", "budget", budget(req, Estimates.model_validate_json(raw)), True
                    )
    except TimeoutError as exc:
        raise SelectionFailure("deadline", 504) from exc
    except ValidationError as exc:
        raise SelectionFailure("invalid_format") from exc
