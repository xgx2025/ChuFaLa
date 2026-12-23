"""Return only a replacement order. Java owns the snapshots, diff and version commit."""

from typing import Literal

from pydantic import Field

from chufala_ai.api.advance import Attraction, Constraints
from chufala_ai.api.contracts import Contract, Id
from chufala_ai.planning.timetable import schedule


class Scope(Contract):
    planId: Id
    baseVersion: int = Field(ge=1)
    day: int = Field(strict=True, ge=1, le=14)
    window: Literal["rain-morning-outdoor"]


class Change(Scope):
    route: list[Attraction] = Field(min_length=1, max_length=6)
    starts: dict[Id, int]
    locked: list[Id]
    used: list[Id]
    candidates: list[Attraction] = Field(max_length=80)
    rules: Constraints


class Proposal(Scope):
    ids: list[Id]
    reason: Literal["ready", "locked", "unchanged", "conflict"]


def propose(req: Change) -> Proposal:
    def reply(reason, route: list[Attraction] | None = None):
        return Proposal(
            planId=req.planId,
            baseVersion=req.baseVersion,
            day=req.day,
            window=req.window,
            reason=reason,
            ids=[p.id for p in route or []],
        )

    if set(req.starts) != {p.id for p in req.route}:
        return reply("conflict")
    targets = [
        i for i, p in enumerate(req.route) if req.starts[p.id] < 720 and p.setting == "outdoor"
    ]
    if not targets:
        return reply("unchanged")
    route = req.route.copy()
    if any(route[i].id in req.locked or route[i].name in req.rules.mustVisit for i in targets):
        return reply("locked")
    fixed = {stop.id: req.starts[stop.id] for i, stop in enumerate(route) if i not in targets}
    choices = sorted(
        [
            p
            for p in req.candidates
            if p.setting == "indoor"
            and p.id not in req.used
            and p.name not in req.rules.avoid
            and p.id not in req.locked
        ],
        key=lambda p: (p.priceCents is None, p.priceCents or 0),
    )
    for i in targets:
        for option in choices:
            if any(p.id == option.id for p in route):
                continue
            trial = route[:i] + [option] + route[i + 1 :]
            times = schedule(trial, req.rules, fixed)
            if times and all(times[j] + trial[j].duration <= 720 for j in targets):
                route = trial
                break
        else:
            return reply("conflict")
    return reply("ready", route)
