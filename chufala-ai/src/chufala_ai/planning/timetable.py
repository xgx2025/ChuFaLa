"""Bounded local search over one day's stops. All times are local minutes after midnight."""

import math
import re
import time
from collections import defaultdict
from datetime import timedelta

from chufala_ai.api.advance import Advance, Attraction, Constraints, Hotel, Stays, TimedRoutes
from chufala_ai.api.budget_protocol import StepRequest
from chufala_ai.api.contracts import Schedule
from chufala_ai.models.deepseek import SelectionFailure

HOURS = re.compile(
    r"(?<![0-9])([01]?[0-9]|2[0-3]):([0-5][0-9]) *[-~至—] *([01]?[0-9]|2[0-3]|24):([0-5][0-9])"
)


def slot(place: Attraction, arrival: int) -> int | None:
    hours = place.openTime or ""
    if any(word in hours for word in ("闭", "暂停", "不开放")):
        return None
    windows = [(0, 1440)] if "全天" in hours or "24小时" in hours else []
    for match in HOURS.finditer(hours):
        a, b, c, d = map(int, match.groups())
        windows.append((60 * a + b, 60 * c + d))
    for start, end in sorted(windows):
        visit = max(arrival, start)
        if visit + place.duration <= end <= 1440:
            return visit
    return None


def distance(origin: list[float] | None, destination: list[float] | None) -> float | None:
    if not origin or not destination:
        return None
    lon, lat = map(math.radians, origin)
    lon2, lat2 = map(math.radians, destination)
    a = (
        math.sin((lat2 - lat) / 2) ** 2
        + math.cos(lat) * math.cos(lat2) * math.sin((lon2 - lon) / 2) ** 2
    )
    return 6371 * 2 * math.atan2(math.sqrt(a), math.sqrt(max(0, 1 - a)))


def schedule(
    route: list[Attraction], rules: Constraints, fixed: dict[str, int] | None = None
) -> list[int] | None:
    starts: list[int] = []
    arrival = 540
    walked = 0.0
    rest = (
        20 if rules.group != "普通" or rules.pace == "轻松" else 5 if rules.pace == "紧凑" else 10
    )
    speed = {"步行": 4, "驾车": 20, "公交": 10}[rules.transport]
    for i, stop in enumerate(route):
        if i:
            km = distance(route[i - 1].position, stop.position)
            if rules.maxWalkKm is not None:
                if km is None:
                    return None
                walked += km
                if walked > rules.maxWalkKm:
                    return None
            arrival += rest + (30 if km is None else max(1, math.ceil(km * 60 / speed)))
        lock = (fixed or {}).get(stop.id)
        start = slot(stop, max(arrival, lock or 0))
        if start is None or (lock is not None and start != lock):
            return None
        starts.append(start)
        arrival = start + stop.duration
    return starts


def area(place: Attraction):
    if place.position:
        return tuple(math.floor(x * 20) for x in place.position)
    return (place.address or "")[:6]


def rank(
    req: Advance | StepRequest, stop: Attraction, prefix: list[Attraction], rain: bool
) -> float:
    score = sum(4 for p in req.plan.preferences if p[:2] in (stop.name or "") + (stop.tags or ""))
    if rain:
        score += {"indoor": 12, "unknown": 0, "outdoor": -12}[stop.setting]
    if prefix:
        last = prefix[-1]
        score += 2 * (area(last) == area(stop)) - 2 * (last.tags == stop.tags)
        km = distance(last.position, stop.position)
        score -= min(8, km if km is not None else 5)
    if stop.rating and re.fullmatch(r"[0-9](\.[0-9]+)?", stop.rating):
        score += float(stop.rating)
    allowance = req.plan.budgetCents / (req.plan.people * req.plan.dayNum)
    return score - min(
        10, (stop.priceCents if stop.priceCents is not None else allowance) / max(1, allowance) * 5
    )


def grouped_order(
    req: Advance | StepRequest, row: list[Attraction], rain: bool
) -> list[Attraction]:
    # Form neighbourhoods before evaluating any legs. Never build a city-wide matrix.
    groups: dict[object, list[Attraction]] = defaultdict(list)
    for stop in row:
        groups[area(stop)].append(stop)
    ordered: list[Attraction] = []
    while groups:
        best = max(
            (p for group in groups.values() for p in group),
            key=lambda p: rank(req, p, ordered, rain),
        )
        group = groups.pop(area(best))
        while group:
            pick = max(group, key=lambda p: rank(req, p, ordered, rain))
            group.remove(pick)
            ordered.append(pick)
    return ordered


def arrange(req: Advance | StepRequest, seeds: list[Schedule]) -> TimedRoutes:
    rules = req.plan.constraints
    places = {a.id: a for a in req.state.attractions if a.name not in rules.avoid}
    required = [a for a in places.values() if a.name in rules.mustVisit]
    if len(required) != len(set(rules.mustVisit)):
        return TimedRoutes(schedules=[], repairs=[], conflictDay=1)
    days = [[places[i] for i in seed.attractionIds if i in places] for seed in seeds]
    used = {p.id for row in days for p in row}
    for item in required:
        if item.id not in used:
            row = min(days, key=lambda row: (sum(p in required for p in row), len(row)))
            if len(row) == 6:
                optional = next((p for p in reversed(row) if p not in required), None)
                if not optional:
                    return TimedRoutes(schedules=[], repairs=[], conflictDay=days.index(row) + 1)
                row.remove(optional)
                used.remove(optional.id)
            row.append(item)
            used.add(item.id)

    repairs = []
    output = []
    for day, row in enumerate(days, 1):
        if time.time() * 1000 >= req.deadlineEpochMs:
            raise SelectionFailure("deadline", 504)
        date = (req.plan.startDate + timedelta(days=day - 1)).isoformat()
        rain = any(c.date == date and "雨" in c.dayweather for c in req.state.forecasts)
        spare = [p for p in places.values() if p.id not in used]
        if not row and spare:
            row.append(max(spare, key=lambda p: rank(req, p, [], rain)))
            spare.remove(row[0])
            used.add(row[0].id)
        # Greedy area and preference ordering. Keep model membership except in rain.
        ordered: list[Attraction] = []
        for pick in grouped_order(req, row, rain):
            if rain and pick.setting == "outdoor" and pick not in required:
                indoor = [
                    p for p in spare if p.setting == "indoor" and schedule([*ordered, p], rules)
                ]
                if indoor:
                    pick = max(indoor, key=lambda p: rank(req, p, ordered, rain))
                    spare.remove(pick)
            ordered.append(pick)
        rounds = 0
        if not schedule(ordered, rules):
            rounds = 1
            # First repair only reorders the affected date.
            ordered = next(
                (
                    trial
                    for trial in (
                        row,
                        sorted(row, key=lambda p: slot(p, 540) or 1441),
                        *[
                            ordered[i : i + 1] + ordered[:i] + ordered[i + 1 :]
                            for i in range(1, len(ordered))
                        ],
                    )
                    if schedule(trial, rules)
                ),
                ordered,
            )
        if not schedule(ordered, rules):
            rounds = 2
            # One replacement, never drop a mandatory visit.
            trials = (
                ordered[:i] + [p] + ordered[i + 1 :]
                for i in reversed(range(len(ordered)))
                if ordered[i] not in required
                for p in sorted([*spare, *row], key=lambda p: -rank(req, p, ordered[:i], rain))
                if p not in ordered
            )
            for trial in trials:
                if time.time() * 1000 >= req.deadlineEpochMs:
                    raise SelectionFailure("deadline", 504)
                if schedule(trial, rules):
                    ordered = trial
                    break
        repairs.append(rounds)
        if not schedule(ordered, rules):
            return TimedRoutes(schedules=[], repairs=repairs, conflictDay=day)
        used.difference_update(p.id for p in row)
        used.update(p.id for p in ordered)
        tips = dict(zip(seeds[day - 1].attractionIds, seeds[day - 1].tips or [], strict=False))
        output.append(
            Schedule(
                attractionIds=[p.id for p in ordered], tips=[tips.get(p.id, "") for p in ordered]
            )
        )
    return TimedRoutes(schedules=output, repairs=repairs)


def nearby_stays(req: Advance | StepRequest) -> Stays:
    places = {a.id: a.position for a in req.state.attractions}
    choices: list[list[str]] = []
    for day in req.plan.nights():
        end = places[req.state.routes[day - 1][-1]]
        start = places[req.state.routes[day][0]]

        def score(h: Hotel, end=end, start=start):
            legs = [distance(pos, h.position) for pos in (end, start)]
            stay = req.plan.constraints.continuousStay and choices and h.id in choices[-1][:1]
            return sum(10 if x is None else x for x in legs) - (10 if stay else 0)

        choices.append([h.id for h in sorted(req.state.hotels, key=score)[:3]])
    return Stays(stays=choices, missing=bool(choices and not req.state.hotels))
