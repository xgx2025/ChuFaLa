from fastapi.testclient import TestClient
from fixtures import SETTINGS
from test_timetable import sample
from test_workflow import AUTH

from chufala_ai.main import create_app
from chufala_ai.planning.proposal import Change, propose


def change():
    req = sample(["全天", "13:00-18:00", "09:00-11:00"])
    return Change(
        planId="19",
        baseVersion=2,
        day=2,
        window="rain-morning-outdoor",
        route=req.state.attractions[:2],
        starts={"0": 540, "1": 780},
        used=["0", "1"],
        locked=["1"],
        candidates=req.state.attractions,
        rules=req.plan.constraints,
    )


def test_locked_and_unsuitable_alternatives():
    request = change()
    assert propose(request).ids == ["2", "1"]
    request.locked.append("0")
    assert propose(request).reason == "locked"
    request.locked.clear()
    request.rules.avoid = ["2"]
    assert propose(request).reason == "conflict"
    request.rules.avoid.clear()
    request.candidates[2].openTime = "11:10-16:00"
    assert propose(request).reason == "conflict"
    request.candidates[2].openTime = "全天"
    request.starts["1"] = 660
    assert propose(request).reason == "conflict"


def test_proposal_scope_and_auth():
    with TestClient(create_app(SETTINGS)) as client:
        path = "/internal/v1/plans/propose"
        body = change().model_dump()
        assert client.post(path, json=body).status_code == 401
        wrong = client.post(path, json=body, headers={**AUTH, "X-AI-Owner": "previous"})
        assert wrong.status_code == 409 and wrong.json()["error"] == "wrong_owner"
        for day in (0, 15, "2", True, 1.5):
            assert client.post(path, json={**body, "day": day}, headers=AUTH).status_code == 422
        for day in (1, 3, 14):
            result = client.post(path, json={**body, "day": day}, headers=AUTH).json()
            assert result["day"] == day and result["ids"] == ["2", "1"]
        assert client.post(path, json=body, headers=AUTH).json() == {
            "ids": ["2", "1"],
            "planId": "19",
            "day": 2,
            "window": "rain-morning-outdoor",
            "baseVersion": 2,
            "reason": "ready",
        }
