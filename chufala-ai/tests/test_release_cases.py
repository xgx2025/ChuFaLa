"""M6 offline planning matrix. Synthetic snapshots, fixed selections, no provider access."""

import json
import time
from datetime import date, timedelta

import httpx
import pytest
from fastapi.testclient import TestClient
from fixtures import SETTINGS
from test_workflow import AUTH, PATH

from chufala_ai.main import create_app

START = date(2030, 4, 1)
CITIES = [
    ("杭州", 120.15, 30.25, 1),
    ("成都", 104.06, 30.67, 2),
    ("上海", 121.47, 31.23, 3),
    ("大理", 100.23, 25.60, 5),
    ("西安", 108.94, 34.34, 14),
]
GROUPS = [("普通", "步行", 1, 1), ("亲子", "公交", 4, 2), ("长者", "驾车", 3, 2)]


@pytest.mark.parametrize("city,x,y,days", CITIES)
@pytest.mark.parametrize("group,mode,people,rooms", GROUPS)
@pytest.mark.parametrize("scenario", ["clear", "rain-low-budget", "no-data", "conflict"])
def test_release_case(city, x, y, days, group, mode, people, rooms, scenario):
    # The first stop in the conflict case cannot fit even on an otherwise empty day.
    conflict = scenario == "conflict"
    missing = scenario == "no-data"
    tight = scenario == "rain-low-budget"
    limit = 100 if tight else 5000000
    dates = [(START + timedelta(days=i)).isoformat() for i in range(days)]
    plan = {
        "destination": city,
        "startDate": dates[0],
        "dayNum": days,
        "budgetCents": limit,
        "preferences": ["历史文化"],
        "people": people,
        "roomCount": rooms,
        "checkIn": dates[0],
        "checkOut": dates[-1],
        "constraints": {
            "group": group,
            "transport": mode,
            "mustVisit": ["晨馆"],
            "avoid": ["禁选馆"],
        },
    }
    ids = [str(i) for i in range(1, days + 2)]
    routes = [ids[:2], *[[item] for item in ids[2:]]]
    stops = [
        {
            "id": item,
            "name": "晨馆" if i == 0 else f"{city}合成展馆{i}",
            "address": None,
            "tags": None,
            "openTime": "11:00-12:00" if i == 1 else "09:00-10:00",
            "duration": 60,
            "position": [x + 0.01 * (i % 2), y],
            "setting": "indoor",
            "priceCents": 1005,
        }
        for i, item in enumerate(ids)
    ]
    if conflict:
        stops[0]["openTime"] = "09:00-09:30"
    hotels = [
        {"id": "91", "name": "近店", "priceCents": 10001, "position": [x, y], "rating": None},
        {"id": "92", "name": "远店", "priceCents": 5001, "position": [x + 0.2, y], "rating": None},
    ]
    sky = "小雨" if tight else "晴"
    state = {
        "attractions": [*stops, dict(stops[0], id="99", name="禁选馆")],
        "hotels": [] if missing else hotels,
        "routes": [],
        "stays": [],
        "forecasts": []
        if missing
        else [{"date": d, "dayweather": sky, "daytemp": "20", "nighttemp": "15"} for d in dates],
        "queriedAt": "2030-03-31T01:00:00Z",
        "estimates": {"交通费用": 0},
    }
    task = f"case-{days}-{people}-{scenario}"
    model_calls = []

    async def provider(request):
        prompt = json.loads(json.loads(request.content)["messages"][1]["content"])
        assert [p["id"] for p in prompt["candidates"]] == ids
        model_calls.append(prompt["destination"])
        content = json.dumps({"schedules": [{"attractionIds": row} for row in routes]})
        return httpx.Response(
            200,
            json={
                "id": "fixture",
                "created": 1,
                "object": "chat.completion",
                "model": SETTINGS.model,
                "choices": [
                    {
                        "index": 0,
                        "finish_reason": "stop",
                        "message": {"role": "assistant", "content": content},
                    }
                ],
            },
        )

    with TestClient(create_app(SETTINGS, httpx.MockTransport(provider))) as client:
        step = "FetchCandidates"

        def advance(expected):
            nonlocal step
            response = client.post(
                PATH,
                headers=AUTH,
                json={
                    "taskId": task,
                    "attempt": 1,
                    "stepId": step,
                    "workflowVersion": "python-v2",
                    "schemaVersion": 1,
                    "deadlineEpochMs": int(time.time() * 1000) + 10000,
                    "plan": plan,
                    "state": state,
                },
            )
            assert response.status_code == 200, response.text
            result = response.json()
            assert (result["taskId"], result["stepId"], result["nextStep"]) == (
                task,
                step,
                expected,
            )
            step = expected
            return result["state"]

        candidates = advance("PlanItinerary")
        assert candidates == {"attractionIds": ids, "hotelIds": [] if missing else ["91", "92"]}
        state["attractions"] = stops
        chosen = advance("WeatherInquiry")
        assert model_calls == [city]
        if conflict:
            assert chosen["conflictDay"] == 1 and chosen["schedules"] == []
            return
        state["routes"] = [day["attractionIds"] for day in chosen["schedules"]]
        assert state["routes"] == routes
        forecasts = advance("DistanceCalculation")["days"]
        assert [row["date"] for row in forecasts] == dates
        assert {row["weather"] for row in forecasts} == {"暂无预报" if missing else sky}
        assert advance("RecommendHotel")["starts"] == [[540, 660]] + [[540]] * (days - 1)
        state["stays"] = advance("CalculateBudget")["stays"]
        assert state["stays"] == ([[]] if missing else [["91", "92"]]) * (days - 1)
        costs = advance("Save")
        nights = rooms * (days - 1)
        total = 1005 * people * (days + 1) + nights * (0 if missing else 5001 if tight else 10001)
        assert costs["roomNights"] == nights
        assert costs["totalCents"] == total and costs["overBudgetCents"] == max(total - limit, 0)
        assert costs["hotelAdjusted"] == (tight and nights > 0)
        assert costs["stays"] == ([["92"]] * (days - 1) if tight else state["stays"])
        assert costs["missing"] == [f"第{i}晚房价" for i in range(1, days) if missing] + [
            "餐饮费用"
        ]
        assert model_calls == [city]
