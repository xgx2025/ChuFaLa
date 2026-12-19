import asyncio
import time
from concurrent.futures import ThreadPoolExecutor
from threading import Event

import httpx
import pytest
from fastapi.testclient import TestClient
from fixtures import SETTINGS, sample

from chufala_ai.api.advance import Advance
from chufala_ai.main import create_app
from chufala_ai.planning.workflow import Estimate, Estimates, budget, candidates, leg, next_slot

PATH = "/internal/v1/plans/advance"
STOP = "/internal/v1/plans/stop"
AUTH = {"Authorization": "Bearer test-only"}


def payload(step="PlanItinerary"):
    plan = sample("request")
    places = plan.pop("candidates")
    for place in places:
        place["position"] = None
    task = plan.pop("taskId")
    plan.update(roomCount=2, checkIn="2030-04-02", checkOut="2030-04-03")
    return {
        "taskId": task,
        "attempt": 1,
        "workflowVersion": "python-v1",
        "schemaVersion": 1,
        "stepId": step,
        "deadlineEpochMs": int(time.time() * 1000) + 10000,
        "plan": plan,
        "state": {
            "attractions": places,
            "hotels": [],
            "routes": [["11", "12"], ["13"], ["14"]],
            "stays": [[]],
            "forecasts": [],
            "queriedAt": "2030-03-31T01:00:00Z",
        },
    }


def test_cancel_in_flight_and_stop_before_dispatch():
    started = Event()
    stopped = Event()

    async def block(_: httpx.Request) -> httpx.Response:
        started.set()
        try:
            await asyncio.sleep(10)
        finally:
            stopped.set()
        raise AssertionError("should have been cancelled")

    with (
        TestClient(create_app(SETTINGS, httpx.MockTransport(block))) as client,
        ThreadPoolExecutor() as pool,
    ):
        data = payload()
        key = {"taskId": data["taskId"], "attempt": 1}
        assert client.post(PATH, json=data).status_code == 401
        assert client.post(STOP, json=key).status_code == 401
        call = pool.submit(client.post, PATH, json=data, headers=AUTH)
        assert started.wait(4)
        assert client.post(PATH, json=data, headers=AUTH).json()["error"] == "in_flight"
        assert client.post(STOP, json=key, headers=AUTH).status_code == 200
        assert call.result(3).status_code == 409
        assert stopped.wait(1)
        assert client.post(PATH, json=data, headers=AUTH).json()["error"] == "stopped"
        data.update(attempt=2, stepId="FetchCandidates")
        assert client.post(PATH, json=data, headers=AUTH).status_code == 200


def test_invalid_version_deadline_and_degraded_steps_do_not_call_model():
    def unexpected(_: httpx.Request) -> httpx.Response:
        raise AssertionError("model called")

    with TestClient(create_app(SETTINGS, httpx.MockTransport(unexpected))) as client:

        def run(data):
            return client.post(PATH, json=data, headers=AUTH)

        assert run(dict(payload(), schemaVersion=2)).status_code == 422
        assert run(dict(payload(), deadlineEpochMs=1)).status_code == 504
        assert run(payload("RecommendHotel")).json()["state"] == {"stays": [[]], "missing": True}
        data = payload("RecommendHotel")
        data["plan"]["checkOut"] = data["plan"]["checkIn"]
        data["state"]["hotels"] = [{"id": "1", "name": "旅店", "rating": None, "priceCents": 1}]
        assert run(data).json()["state"] == {"stays": [], "missing": False}
        assert run(payload("WeatherInquiry")).json()["state"]["days"][0] == {
            "date": "2030-04-01",
            "weather": "暂无预报",
            "temperature": None,
        }
        assert run(payload("DistanceCalculation")).json()["state"]["legs"][0][0] == {
            "distance": "暂无坐标",
            "drivingTime": None,
        }


def test_limits_sorting_hours_distance():
    data = payload("FetchCandidates")
    state = data["state"]
    state["attractions"] = [
        dict(
            state["attractions"][0],
            id=str(i),
            tags="自然" if i == 55 else "",
            openTime="闭馆" if i == 0 else "全天",
        )
        for i in range(60)
    ]
    state["hotels"] = [
        {"id": str(i), "name": "自然" if i == 25 else "旅舍", "rating": None, "priceCents": 1}
        for i in range(30)
    ]
    delta = candidates(Advance.model_validate(data))
    assert delta.attractionIds == ["55", *map(str, range(1, 50))]
    assert delta.hotelIds == ["25", *map(str, range(19))]
    assert next_slot("09:00-12:00 14:00-16:00", 760) == 840
    assert next_slot("09:00-12:00", 760) is None
    assert leg([120, 30], [120, 30]).drivingTime == "1分钟"


@pytest.mark.parametrize("people", [1, 2, 10, 30])
@pytest.mark.parametrize("price", [None, 0, 12345])
@pytest.mark.parametrize("limit", [0, 2000000])
def test_room_nights_and_known_subtotal(people, price, limit):
    data = payload("CalculateBudget")
    data["plan"].update(people=people, roomCount=people, budgetCents=limit)
    state = data["state"]
    state.update(
        hotels=[
            {"id": "1", "name": "旅店", "rating": None, "priceCents": price},
            {"id": "2", "name": "客舍", "rating": None, "priceCents": 1},
        ],
        stays=[["1"]],
    )
    req = Advance.model_validate(data)
    result = budget(req, Estimates(budgetList=[Estimate(category="交通费用", amountCents=0)]))
    adjusted = price == 12345 and limit == 0
    assert result.hotelAdjusted == adjusted
    assert result.stays == ([["2"]] if adjusted else [["1"]])
    assert result.totalCents == (6000 + (1 if adjusted else (price or 0))) * people
    assert result.roomNights == people
    assert result.missing == (["第2晚房价", "餐饮费用"] if price is None else ["餐饮费用"])
    assert req.state.routes == state["routes"]
