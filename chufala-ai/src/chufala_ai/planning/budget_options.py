"""Pure, single-change budget previews over an already validated candidate snapshot."""

from typing import Literal

from chufala_ai.api.advance import Advance
from chufala_ai.api.budget_protocol import BudgetInput
from chufala_ai.api.contracts import Cents, Contract, Id
from chufala_ai.planning.timetable import schedule
from chufala_ai.planning.workflow import estimate, nightly_prices


class Change(Contract):
    direction: Literal["lodging", "tickets"]
    day: int
    before: Id
    after: Id
    savingsCents: Cents


def options(
    req: Advance | BudgetInput,
    locked_stops: frozenset[str] = frozenset(),
    locked_nights: frozenset[int] = frozenset(),
    *,
    previous: Change | None = None,
) -> list[Change]:
    """One best feasible substitution per direction. Prefer earlier days and stable IDs."""
    if isinstance(req, BudgetInput):
        locked_stops = locked_stops.union(req.lockedStops)
        locked_nights = locked_nights.union(req.lockedNights)
    elif req.stepId != "CalculateBudget":
        raise ValueError("expected budget snapshot")
    if not estimate(req).overBudgetCents:
        return []
    plan, state = req.plan, req.state
    rules = plan.constraints
    rates = nightly_prices(req)
    places = {p.id: p for p in state.attractions}
    used = {stop for route in state.routes for stop in route}
    changes: list[Change] = []
    for day, row in zip(plan.nights(), state.stays, strict=True):
        if day in locked_nights or not row:
            continue
        price = rates[day, row[0]]
        for hotel in state.hotels:
            alt_price = rates[day, hotel.id]
            if (
                hotel.name
                and hotel.name.strip()
                and price is not None
                and alt_price is not None
                and price > alt_price
            ):
                changes.append(
                    Change(
                        direction="lodging",
                        day=day,
                        before=row[0],
                        after=hotel.id,
                        savingsCents=(price - alt_price) * plan.roomCount,
                    )
                )

    spare = [
        p
        for p in state.attractions
        if p.id not in used
        and p.priceCents is not None
        and p.name
        and p.name.strip()
        and p.name not in rules.avoid
    ]
    for day, row in enumerate(state.routes, 1):
        route = [places[item] for item in row]
        starts = req.starts[day - 1] if isinstance(req, BudgetInput) else schedule(route, rules)
        if not starts:
            raise ValueError("invalid original timetable")
        fixed = {item: t for item, t in zip(row, starts, strict=True) if item in locked_stops}
        for i, stop in enumerate(route):
            if stop.id in locked_stops or stop.name in rules.mustVisit or not stop.priceCents:
                continue
            for alt in spare:
                if alt.priceCents is None or alt.priceCents >= stop.priceCents:
                    continue
                if schedule([*route[:i], alt, *route[i + 1 :]], rules, fixed):
                    changes.append(
                        Change(
                            direction="tickets",
                            day=day,
                            before=stop.id,
                            after=alt.id,
                            savingsCents=(stop.priceCents - alt.priceCents) * plan.people,
                        )
                    )

    best: dict[str, Change] = {}
    for change in sorted(changes, key=lambda c: (-c.savingsCents, c.day, c.before, c.after)):
        # At most two revisions. After a price refresh the reverse substitution
        # could otherwise count as a second saving while returning to draft one.
        if previous and (
            change.direction == previous.direction
            and change.day == previous.day
            and change.before == previous.after
            and change.after == previous.before
        ):
            continue
        best.setdefault(change.direction, change)
    return [best[k] for k in ("lodging", "tickets") if k in best]


def apply_change[T: (Advance, BudgetInput)](
    req: T,
    change: Change,
    locked_stops: frozenset[str] = frozenset(),
    locked_nights: frozenset[int] = frozenset(),
    *,
    previous: Change | None = None,
) -> T:
    """Recompute offers, then apply exactly one of them on a private copy."""
    if change not in options(req, locked_stops, locked_nights, previous=previous):
        raise ValueError("unavailable change")
    updated = req.model_copy(deep=True)
    if change.direction == "lodging":
        index = req.plan.nights().index(change.day)
        updated.state.stays[index] = [change.after]
    else:
        route = updated.state.routes[change.day - 1]
        route[route.index(change.before)] = change.after
        if isinstance(updated, BudgetInput):
            places = {p.id: p for p in updated.state.attractions}
            times = updated.starts[change.day - 1]
            fixed = {i: t for i, t in zip(route, times, strict=True) if i in updated.lockedStops}
            starts = schedule([places[i] for i in route], updated.plan.constraints, fixed)
            if not starts:
                raise ValueError("infeasible change")
            updated.starts[change.day - 1] = starts
    before, after = estimate(req), estimate(updated)
    if (
        before.totalCents - after.totalCents != change.savingsCents
        or before.missing != after.missing
    ):
        raise ValueError("inconsistent estimate")
    return updated
