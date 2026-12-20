import time

import pytest
from test_workflow import payload

from chufala_ai.api.advance import Advance, Attraction, Constraints
from chufala_ai.api.contracts import Schedule
from chufala_ai.models.deepseek import SelectionFailure
from chufala_ai.planning.timetable import arrange, nearby_stays, schedule
from chufala_ai.planning.workflow import next_slot


def sample(hours: list[str], rain=False, **rules):
    data = payload()
    data["workflowVersion"] = "python-v2"
    data["plan"].update(dayNum=1, checkIn="2030-04-01", checkOut="2030-04-01", constraints=rules)
    places = data["state"]["attractions"]
    data["state"]["attractions"] = [
        dict(
            places[0],
            id=str(i),
            name=str(i),
            openTime=h,
            setting="indoor" if i == 2 else "outdoor",
            position=[120 + i * 0.051, 30],
        )
        for i, h in enumerate(hours)
    ]
    if rain:
        data["state"]["forecasts"] = [
            {"date": "2030-04-01", "dayweather": "小雨", "daytemp": "16", "nighttemp": "12"}
        ]
    return Advance.model_validate(data)


NARROW = "09:00-10:00"
SEED = [Schedule(attractionIds=["0", "1"])]


def test_reproduce_double_booking_and_fail_closed():
    req = sample([NARROW, NARROW], mustVisit=["0", "1"])
    assert next_slot(NARROW, next_slot(NARROW) or 0) == 540
    assert schedule(req.state.attractions, req.plan.constraints) is None
    result = arrange(req, SEED)
    assert result.repairs == [2] and result.conflictDay == 1 and not result.schedules


def test_lunch_duration_and_transit():
    req = sample([NARROW, "09:00-11:30 13:00-17:00"])
    assert schedule(req.state.attractions, Constraints()) == [540, 780]
    req.state.attractions[1].openTime = "全天"
    assert schedule(req.state.attractions, Constraints()) == [540, 640]
    req.state.attractions[1].position = None
    assert schedule(req.state.attractions, Constraints()) == [540, 640]
    assert schedule(req.state.attractions, Constraints(maxWalkKm=10)) is None


@pytest.mark.parametrize(
    "hours,expected,rounds",
    [
        ([NARROW, "全天"], ["0", "1"], 0),
        (["全天", NARROW], ["1", "0"], 1),
        ([NARROW, NARROW, "全天"], ["0", "2"], 2),
    ],
)
def test_local_baseline(hours, expected, rounds):
    req = sample(hours, mustVisit=["0"])
    result = arrange(req, SEED)
    assert result.repairs == [rounds]
    assert result.schedules[0].attractionIds == expected


def test_rain_locks_and_zero_nights():
    req = sample(["全天"] * 3, rain=True, mustVisit=["0"])
    assert set(arrange(req, SEED).schedules[0].attractionIds) == {"0", "2"}
    assert not nearby_stays(req).stays and not nearby_stays(req).missing
    req.plan.constraints.avoid = ["2"]
    assert set(arrange(req, SEED).schedules[0].attractionIds) == {"0", "1"}


def test_local_repair_obeys_deadline():
    req = sample([NARROW, NARROW, "全天"])
    req.deadlineEpochMs = int(time.time() * 1000) - 1
    with pytest.raises(SelectionFailure):
        arrange(req, SEED)


def test_local_repair_preserves_other_dates():
    data = payload()
    req = Advance.model_validate(data)
    places: list[Attraction] = req.state.attractions
    places[0].openTime = "全天"
    places[1].openTime = NARROW
    seeds = [Schedule(attractionIds=row) for row in req.state.routes]
    out = arrange(req, seeds)
    assert [s.attractionIds for s in out.schedules] == [["12", "11"], ["13"], ["14"]]
    assert out.repairs == [1, 0, 0]
