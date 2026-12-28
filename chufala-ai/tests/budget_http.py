"""Run explicitly with --group graph-test. Never reads a configured service address."""

import asyncio
import importlib
import json
import os
import socket
import subprocess
import sys
import tempfile
import time
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from copy import deepcopy
from pathlib import Path
from typing import Any
from uuid import uuid4

import httpx
import psycopg
import pytest
from fixtures import M0, ROOT

from chufala_ai.api import budget_protocol as wire
from chufala_ai.budget.identity import evidence, input_digest

START = json.loads((M0.parent / "budget/contract/internal.json").read_text(encoding="utf8"))[
    "start"
]["body"]
AUTH = {"Authorization": "Bearer test-only"}
CAP = "/internal/v2/capabilities"
BASE = "/internal/v2/plans/"
MODELS = {"step": wire.StepRequest, "start": wire.StartRequest, "resume": wire.ResumeRequest}


def uid():
    return str(uuid4())


def deadline():
    return int(time.time() * 1000) + 30000


def sign(req):
    model = MODELS["resume" if "command" in req else "start" if "snapshot" in req else "step"]
    req["operation"]["inputDigest"] = input_digest(model.model_validate(req))
    return req


def start(limit=100000):
    req = deepcopy(START)
    req["deadlineEpochMs"] = deadline()
    req["operation"].update(taskId=uid(), operationId=uid())
    req["graph"]["threadId"] = uid()
    req["snapshot"]["plan"]["budgetCents"] = limit
    return sign(req)


def step(name="PlanItinerary", base=None):
    req = deepcopy(base or start())
    req["operation"].update(stepId=name, operationId=uid())
    req.pop("graph")
    snap = req.pop("snapshot")
    req.update(plan=snap["plan"], state=snap["state"])
    return sign(req)


def bound(req, epoch=None):
    operation = dict(req["operation"])
    if epoch:
        operation.update(epoch=epoch)
    return {"operation": operation, "graph": req.get("graph"), "deadlineEpochMs": deadline()}


def resume(parent, snapshot, direction=None, refresh=False):
    req = deepcopy(bound(parent, parent["operation"]["epoch"] + 1))
    outcome = parent["outcome"]
    draft = outcome["draft"]
    req["graph"].update(
        expectedCheckpointId=parent["checkpointId"], baseDraftVersion=draft["draftVersion"]
    )
    req["operation"]["operationId"] = uid()
    cmd = {"interruptId": outcome["interruptId"]}
    if refresh:
        cmd.update(kind="refresh", invalidatedInteractionId=uid(), snapshot=snapshot)
    else:
        choice = next(
            p for p in outcome["options"] if (p["change"] or {}).get("direction") == direction
        )
        cmd.update(
            kind="choose",
            interactionId=uid(),
            previewDigest=choice["previewDigest"],
            checkedAt="2030-03-31T03:00:00Z",
            evidenceDigest=evidence(wire.BudgetInput.model_validate(snapshot)),
        )
    req["command"] = cmd
    return sign(req)


def port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


class Worker:
    def __init__(self, lab, mode="on", address=None):
        self.lab = lab
        self.port = address or port()
        self.http = httpx.Client(
            base_url=f"http://127.0.0.1:{self.port}", trust_env=False, timeout=12
        )
        self.mode = mode
        self.restart()

    def fault(self, value):
        (self.lab.path / f"fault-{self.port}").write_text(value, encoding="ascii")

    def restart(self):
        self.fault("")
        self.proc = subprocess.Popen(
            [
                sys.executable,
                str(ROOT / "tests/budget_worker.py"),
                str(self.port),
                str(self.lab.path),
                self.mode,
            ],
            env=self.lab.env,
        )
        try:
            for _ in range(100):
                if self.proc.poll() is not None:
                    raise RuntimeError("worker failed")
                try:
                    if self.http.get("/ready", timeout=0.25).status_code == 200:
                        break
                except (httpx.ConnectError, httpx.TimeoutException):
                    pass
                time.sleep(0.04)
            else:
                raise TimeoutError("worker")
            cap = self.http.get(CAP, headers=AUTH)
            if self.mode == "off":
                assert cap.status_code == 404
                return
            data = wire.GraphCapabilities.model_validate(cap.json())
            self.headers = {**AUTH, "X-AI-Owner": data.boot}
        except BaseException:
            self.close()
            raise

    def close(self):
        if self.proc.poll() is None:
            self.proc.terminate()
            self.proc.wait(10)
        self.http.close()

    def post(self, path, req, status=200, headers=None) -> Any:
        response = self.http.post(
            BASE + path, json=req, headers=self.headers if headers is None else headers
        )
        assert response.status_code == status, (
            path,
            status,
            response.status_code,
            response.text[:300],
        )
        data = response.json()
        if status != 200:
            return wire.InternalError.model_validate(data).error
        model = {"inspect": wire.Inspection, "stop": wire.StopReceipt}.get(
            path, wire.OperationResult
        )
        assert model.model_validate(data).model_dump(mode="json") == data
        assert data["operation"] == req["operation"] and data["graph"] == req.get("graph")
        return data

    def inspect(self, req, expected, epoch=None):
        reply = self.post("inspect", bound(req, epoch))
        assert reply["status"] == expected, reply
        return reply["result"]

    def crash(self, fault, path, req):
        self.fault(fault)
        with pytest.raises((httpx.ReadError, httpx.RemoteProtocolError)):
            self.http.post(BASE + path, json=req, headers=self.headers)
        assert self.proc.wait(5) == 37


class Lab:
    a: Worker
    b: Worker

    def __init__(self, path, dsn, db):
        self.path = path
        self.db = db
        self.env = {**os.environ, "AI_BUDGET_GRAPH_DSN": dsn}
        (path / "calls").touch()

    @contextmanager
    def worker(self, mode="on", address=None):
        w = Worker(self, mode, address)
        try:
            yield w
        finally:
            w.close()

    def count(self):
        return len((self.path / "calls").read_text(encoding="ascii").splitlines())

    def init(self):
        subprocess.run([sys.executable, "-m", "chufala_ai.budget.store"], env=self.env, check=True)

    def scalar(self, sql, *args):
        row = self.db.execute(sql, args).fetchone()
        assert row
        return row[0]


@pytest.fixture(scope="module")
def lab():
    if not __debug__ or getattr(os, "geteuid", lambda: 1)() == 0:
        pytest.fail("requires assertions and a non-root test account")
    with pytest.MonkeyPatch.context() as patch:
        for name in list(os.environ):
            if name.startswith(
                ("PG", "AI_", "CHUFALA_", "LANGSMITH", "LANGCHAIN", "DEEPSEEK", "DOUBAO", "OPENAI")
            ):
                patch.delenv(name)
        patch.setenv("LC_ALL", "C")
        pgserver = importlib.import_module("pgserver")
        with tempfile.TemporaryDirectory(prefix="p4-", dir=ROOT / ".venv") as folder:
            path = Path(folder)
            with pgserver.get_server(path / "pg") as server:
                dsn = server.get_uri()
                with psycopg.connect(dsn, autocommit=True) as db:
                    service = Lab(path, dsn, db)
                    assert (
                        Path(service.scalar("SHOW data_directory")).resolve()
                        == (path / "pg").resolve()
                    )
                    with service.worker() as client:
                        print("Temporary PostgreSQL", service.scalar("SHOW server_version"))
                        assert not client.http.get(CAP, headers=AUTH).json()["storageReady"]
                        assert service.scalar("SELECT to_regclass('checkpoints')") is None
                        service.init()
                        service.init()
                        assert client.http.get(CAP, headers=AUTH).json()["storageReady"]
                        service.a = client
                        with service.worker() as second:
                            service.b = second
                            yield service


def test_branch(lab):
    req = start()
    a, b = lab.a, lab.b
    a.inspect(req, "NOT_FOUND")
    wait = a.post("start", req)
    assert a.inspect(req, "FOUND") == wait
    assert wait["outcome"]["draft"]["estimate"]["totalCents"] == 111000
    choice = resume(wait, req["snapshot"], "tickets")
    done = b.post("resume", choice)
    assert done["outcome"]["draft"]["estimate"]["totalCents"] == 97000
    assert a.inspect(choice, "FOUND") == done
    assert a.post("resume", choice) == done


@pytest.mark.parametrize(("direction", "total"), [("lodging", 99000), ("tickets", 97000)])
def test_five_steps_and_graph(lab, direction, total):
    calls = lab.count()
    base = start()
    worker = lab.a
    snap = base["snapshot"]
    for epoch, name in enumerate(wire.DELTAS, 1):
        req = step(name, base)
        req["operation"]["epoch"] = epoch
        if epoch < 3:
            req["state"]["routes"] = []
        req["state"]["stays"] = []
        result = worker.post("step", sign(req))
        delta = result["outcome"]["delta"]
        assert worker.post("step", req) == result
        assert lab.b.inspect(req, "FOUND") == result
        if epoch == 1:
            assert delta == {"attractionIds": ["102", "101", "103"], "hotelIds": ["201", "202"]}
        elif epoch == 2:
            assert [r["attractionIds"] for r in delta["schedules"]] == snap["state"]["routes"]
            assert result["usage"] == {"inputTokens": 123, "outputTokens": 45}
        elif epoch == 3:
            assert len(delta["days"]) == 2 and delta["source"] == "和风天气"
        elif epoch == 4:
            assert delta["starts"] == snap["starts"]
        else:
            assert delta["stays"] == snap["state"]["stays"]
    base["operation"]["epoch"] = 6
    wait = worker.post("start", base)
    assert [p["change"]["savingsCents"] for p in wait["outcome"]["options"]] == [12000, 14000]
    choice = resume(wait, snap, direction)
    ready = lab.b.post("resume", choice)
    assert ready["outcome"]["type"] == "READY_TO_SAVE"
    draft = ready["outcome"]["draft"]
    assert (draft["draftVersion"], draft["revisionCount"]) == (2, 1)
    assert draft["estimate"]["totalCents"] == total
    assert draft["delta"]["direction"] == direction
    expected = deepcopy(snap)
    if direction == "lodging":
        expected["state"]["stays"] = [["202"]]
    else:
        expected["state"]["routes"][0] = ["103"]
        expected["starts"][0] = [600]
    assert evidence(wire.BudgetInput.model_validate(expected)) == draft["draftDigest"]
    assert lab.count() == calls + 1
    print(
        direction,
        "task",
        base["operation"]["taskId"][:8],
        "resume",
        choice["operation"]["operationId"][:8],
        "d2",
        draft["draftDigest"][:16],
        "calls",
        lab.count() - calls,
    )


@pytest.mark.parametrize(
    ("limit", "reason"), [(111000, "within_estimate"), (110999, "over_budget"), (0, "over_budget")]
)
def test_boundaries(lab, limit, reason):
    output = lab.a.post("start", start(limit))["outcome"]
    assert output["reason"] == reason
    assert output["draft"]["estimate"]["overBudgetCents"] == 111000 - limit


def test_nightly_costs_and_missing(lab):
    req = start(200000)
    s = req["snapshot"]
    s["plan"].update(dayNum=3, people=4, roomCount=2, checkOut="2030-04-03")
    s["state"]["routes"].append(["103"])
    s["starts"].append([600])
    s["state"]["stays"].append(["201"])
    s["roomPrices"] += [
        dict(p, date="2030-04-02", priceCents=40000 if i == 0 else 5000)
        for i, p in enumerate(s["roomPrices"])
    ]
    output = lab.a.post("start", sign(req))["outcome"]
    quote = output["draft"]["estimate"]
    assert (quote["lodgingCents"], quote["roomNights"], quote["ticketsCents"]) == (140000, 4, 60000)
    assert [p["change"]["day"] for p in output["options"]] == [2]
    assert output["options"][0]["change"]["savingsCents"] == 70000
    s["plan"].update(checkIn="2030-04-02")
    s["plan"]["budgetCents"] = 0
    s["roomPrices"] = s["roomPrices"][2:]
    s["state"]["stays"].pop(0)
    req = start(0)
    req["snapshot"] = s
    out = lab.a.post("start", sign(req))["outcome"]
    assert out["draft"]["estimate"]["lodgingCents"] == 80000
    assert out["options"][0]["change"]["day"] == 2

    for missing in (True, False):
        req = start(200000)
        s = req["snapshot"]
        s["plan"]["checkOut"] = s["plan"]["checkIn"]
        s["state"]["stays"] = []
        s["roomPrices"] = []
        s["state"]["attractions"][0]["priceCents"] = None if missing else 0
        out = lab.a.post("start", sign(req))["outcome"]
        assert out["reason"] == ("missing" if missing else "within_estimate")
        assert out["draft"]["estimate"]["roomNights"] == 0
        assert bool(out["draft"]["estimate"]["missing"]) == missing

    req = start(200000)
    req["snapshot"]["state"].update(hotels=[], stays=[[]])
    req["snapshot"]["roomPrices"] = []
    out = lab.a.post("start", sign(req))["outcome"]
    assert out["reason"] == "missing" and out["draft"]["estimate"]["missing"] == ["第1晚房价"]


def test_limit_and_acceptance(lab):
    req = start(80000)
    snap = req["snapshot"]
    first = lab.a.post("start", req)
    choose = resume(first, snap, "lodging")
    second = lab.b.post("resume", choose)
    snap["state"]["stays"] = [["202"]]
    two = resume(second, snap, "tickets")
    replay = deepcopy(two)
    replay["command"]["interactionId"] = choose["command"]["interactionId"]
    assert lab.a.post("resume", sign(replay), 409) == "stale_parent"
    third = lab.a.post("resume", two)
    draft = third["outcome"]["draft"]
    assert third["outcome"]["reason"] == "limit"
    assert draft["revisionCount"] == 2 and draft["estimate"]["totalCents"] == 85000
    snap["state"]["routes"][0] = ["103"]
    snap["starts"][0] = [600]
    accept = resume(third, snap)
    fake = deepcopy(accept)
    fake["command"]["previewDigest"] = two["command"]["previewDigest"]
    assert lab.b.post("resume", sign(fake), 409) == "stale_parent"
    ready = lab.b.post("resume", accept)
    assert ready["outcome"] == {
        "type": "READY_TO_SAVE",
        "reason": "accepted",
        "draft": dict(draft, delta=None),
    }
    assert lab.a.post("resume", accept) == ready


def test_no_substitute_or_route(lab):
    req = start()
    req["snapshot"].update(lockedStops=["101"], lockedNights=[1])
    assert lab.a.post("start", sign(req))["outcome"]["reason"] == "no_savings"
    req = start()
    req["snapshot"]["plan"]["constraints"]["mustVisit"].append("江南展馆")
    req["snapshot"]["roomPrices"][1]["priceCents"] = None
    assert lab.a.post("start", sign(req))["outcome"]["reason"] == "no_savings"
    req = start()
    req["snapshot"]["starts"][0] = [1000]
    assert lab.a.post("start", sign(req))["outcome"]["type"] == "NO_SOLUTION"


def test_price_reversal_does_not_offer_the_first_itinerary_again(lab):
    req = start(80000)
    snap = req["snapshot"]
    wait = lab.a.post("start", req)
    second = lab.a.post("resume", resume(wait, snap, "lodging"))
    snap["state"]["stays"] = [["202"]]
    snap["roomPrices"][0]["priceCents"] = 12000
    next_wait = lab.b.post("resume", resume(second, snap, refresh=True))
    assert [p["change"]["direction"] for p in next_wait["outcome"]["options"]] == ["tickets"]


def test_refresh(lab):
    req = start()
    wait = lab.a.post("start", req)
    snap = req["snapshot"]
    fresh = deepcopy(snap)
    fresh["roomPrices"][0]["priceCents"] = 15000
    refresh = resume(wait, fresh, refresh=True)
    changed = lab.b.post("resume", refresh)
    card = changed["outcome"]
    assert card["type"] == "INTERRUPTED" and card["reason"] == "price_changed"
    assert card["draft"]["estimate"]["totalCents"] == 96000
    assert card["draft"]["draftVersion"] == 2 and card["draft"]["revisionCount"] == 0
    assert card["draft"]["delta"] is None
    assert card["refresh"] == {
        "previousDraftVersion": 1,
        "previousTotalCents": 111000,
        "sources": ["nightly_room"],
    }
    assert len(card["options"]) == 1 and card["options"][0]["change"] is None
    assert lab.b.inspect(refresh, "FOUND") == changed
    confirm = resume(changed, fresh)
    old = deepcopy(confirm)
    old["command"]["interactionId"] = refresh["command"]["invalidatedInteractionId"]
    assert lab.a.post("resume", sign(old), 409) == "stale_parent"
    ready = lab.a.post("resume", confirm)
    assert ready["outcome"] == {
        "type": "READY_TO_SAVE",
        "reason": "price_confirmed",
        "draft": card["draft"],
    }
    assert lab.b.inspect(req, "FOUND", epoch=4)["outcome"] == wait["outcome"]
    stale = resume(wait, snap, "tickets")
    stale["operation"]["epoch"] = 3
    assert lab.a.post("resume", stale, 409) == "stale_parent"
    req = start()
    wait = lab.a.post("start", req)
    fresh["roomPrices"][0]["priceCents"] = 31000
    fresh["roomPrices"][1].update(roomId="999", priceCents=None)
    new = lab.a.post("resume", resume(wait, fresh, refresh=True))
    assert new["outcome"]["draft"]["estimate"]["totalCents"] == 112000
    assert new["outcome"]["draft"]["draftVersion"] == 2
    assert new["outcome"]["draft"]["revisionCount"] == 0
    assert [p["change"]["direction"] for p in new["outcome"]["options"]] == ["tickets"]
    assert wait["outcome"]["interruptId"] != new["outcome"]["interruptId"]
    assert lab.a.post("resume", resume(new, snap, "tickets"), 409) == "stale_parent"
    fresh["roomPrices"][1]["sampledAt"] = "2030-03-31T02:00:00Z"
    same = lab.b.post("resume", resume(new, fresh, refresh=True))
    assert same["outcome"]["draft"] == new["outcome"]["draft"]
    assert same["outcome"]["interruptId"] != new["outcome"]["interruptId"]
    assert lab.a.post("resume", resume(same, fresh, refresh=True), 409) == "stale_parent"


@pytest.mark.parametrize("case", ["missing", "no_legal_route", "second_change"])
def test_recheck_boundaries(lab, case):
    calls = lab.count()
    req = start()
    wait = lab.a.post("start", req)
    fresh = deepcopy(req["snapshot"])
    fresh["roomPrices"][0].update(priceCents=19000, sampledAt="2030-03-31T02:00:00.000000001Z")
    if case == "missing":
        fresh["roomPrices"][0]["priceCents"] = None
    elif case == "no_legal_route":
        fresh["state"]["attractions"][1]["openTime"] = "12:00-13:00"
    changed = lab.b.post("resume", resume(wait, fresh, refresh=True))
    outcome = changed["outcome"]
    if case == "no_legal_route":
        assert outcome == {"type": "NO_SOLUTION", "reason": case}
    elif case == "missing":
        assert outcome["reason"] == "missing"
        assert outcome["draft"]["estimate"]["missing"] == ["第1晚房价"]
        assert outcome["options"][0]["change"] is None
        assert lab.a.post("resume", resume(changed, fresh))["outcome"]["reason"] == "accepted"
    else:
        assert outcome["reason"] == "price_changed"
        assert outcome["draft"]["estimate"]["totalCents"] == 100000
        stale = resume(changed, fresh)
        stale["command"]["checkedAt"] = "2030-03-31T02:00:00.000000000Z"
        assert lab.a.post("resume", sign(stale), 409) == "stale_parent"
        fresh["roomPrices"][0]["roomId"] = "999"
        again = lab.a.post("resume", resume(changed, fresh, refresh=True))
        new = again["outcome"]
        assert new["reason"] == "price_changed" and new["draft"]["draftVersion"] == 3
        assert new["draft"]["revisionCount"] == 0
        assert new["refresh"]["previousDraftVersion"] == 2
        assert new["options"] != outcome["options"]
        assert lab.b.post("resume", resume(again, fresh))["outcome"]["reason"] == "price_confirmed"
    assert lab.count() == calls


def test_auth_and_invalid_before_model(lab):
    a = lab.a
    calls = lab.count()
    assert a.http.get(CAP).status_code == 401
    req = step()
    assert a.post("step", req, 401, {}) == "unauthorized"
    assert a.post("step", req, 409, AUTH) == "wrong_owner"
    for path, data in [("step", req), ("inspect", bound(req)), ("stop", bound(req))]:
        assert a.post(path, data, 409, lab.b.headers) == "wrong_owner"
    for amount in (-1, 1000.001, True):
        invalid = deepcopy(req)
        invalid["plan"]["budgetCents"] = amount
        assert a.post("step", invalid, 422) == "invalid_request"
    bad = deepcopy(req)
    bad["operation"]["graphRevision"] = "budget-lab-1"
    assert a.post("step", bad, 422) == "invalid_request"
    req["plan"]["budgetCents"] += 1
    assert a.post("step", req, 422) == "invalid_request"
    req["deadlineEpochMs"] = 1
    assert a.post("step", sign(req), 504) == "deadline"
    for name in ["FetchCandidates", "PlanItinerary"]:
        empty = step(name)
        empty["state"]["attractions"] = []
        result = a.post("step", sign(empty))
        assert result["outcome"]["reason"] == "insufficient_candidates" and result["usage"] is None
    assert lab.count() == calls


def test_bindings_and_receipts(lab):
    a, b = lab.a, lab.b
    req = start()
    wait = a.post("start", req)
    task = req["operation"]["taskId"]
    copy = deepcopy(req)
    copy["snapshot"]["plan"]["budgetCents"] += 1
    assert b.post("start", sign(copy), 409) == "stale_parent"
    for values in [{"threadId": uid()}, {"graphGeneration": 2}]:
        forged = deepcopy(req)
        forged["graph"].update(values)
        assert b.post("start", sign(forged), 409) == "stale_parent"
    other = start()
    other["graph"]["threadId"] = req["graph"]["threadId"]
    assert b.post("start", sign(other), 409) == "stale_parent"
    recovered = b.inspect(req, "FOUND", epoch=3)
    assert recovered == dict(wait, operation=dict(req["operation"], epoch=3))
    assert lab.scalar("SELECT max_epoch FROM budget_task WHERE task_id=%s", task) == 1
    req["operation"]["epoch"] = 3
    assert b.post("start", req) == recovered
    assert a.post("start", dict(req, operation=wait["operation"]), 409) == "stale_parent"
    assert a.post("inspect", bound(req, 2), 409) == "stale_parent"
    assert (
        lab.scalar(
            "SELECT result->'operation'->>'epoch' FROM budget_operation WHERE task_id=%s", task
        )
        == "1"
    )
    good = resume(recovered, req["snapshot"], "tickets")
    for target, key, value in [
        ("graph", "expectedCheckpointId", "not-head"),
        ("graph", "baseDraftVersion", 2),
        ("command", "interruptId", "stale"),
        ("command", "previewDigest", "0" * 64),
        ("command", "evidenceDigest", "1" * 64),
    ]:
        forged = deepcopy(good)
        forged[target][key] = value
        assert a.post("resume", sign(forged), 409) == "stale_parent"
    done = a.post("resume", good)
    old = resume(recovered, req["snapshot"], "lodging")
    old["operation"]["epoch"] = 5
    assert b.post("resume", old, 409) == "stale_parent"
    assert b.inspect(good, "FOUND") == done
    assert b.inspect(req, "FOUND", epoch=5)["outcome"] == wait["outcome"]


def test_two_processes_same_and_different_tasks(lab):
    base = start()
    wait = lab.a.post("start", base)
    choice = resume(wait, base["snapshot"], "tickets")
    with ThreadPoolExecutor(max_workers=8) as pool:

        def attempt(i):
            w = lab.a if i % 2 else lab.b
            return w.http.post(BASE + "resume", json=choice, headers=w.headers)

        replies = list(pool.map(attempt, range(20)))
        assert {r.status_code for r in replies} <= {200, 409}
        assert all(r.json()["error"] == "in_flight" for r in replies if r.status_code == 409)
        ok = [r.json() for r in replies if r.status_code == 200]
        assert ok and all(r == ok[0] for r in ok)
        assert (
            lab.scalar(
                "SELECT count(*) FROM budget_operation WHERE task_id=%s",
                choice["operation"]["taskId"],
            )
            == 2
        )
        many = [start(90000 + i) for i in range(8)]
        states = list(pool.map(lambda req: lab.a.post("start", req), many))
        assert [r["outcome"]["draft"]["estimate"]["limitCents"] for r in states] == list(
            range(90000, 90008)
        )


def test_takeover_same_address(lab):
    req = start()
    with lab.worker() as old:
        wait = old.post("start", req)
        headers = old.headers
        address = old.port
    choice = resume(wait, req["snapshot"], "lodging")
    with lab.worker(address=address) as new:
        assert new.headers != headers
        assert new.post("stop", bound(req), 409, headers) == "wrong_owner"
        assert new.post("resume", choice, 409, headers) == "wrong_owner"
        ready = lab.b.post("resume", choice)
        assert new.inspect(choice, "FOUND") == ready
        assert ready["graph"]["threadId"] == req["graph"]["threadId"]


def test_dropped_call_and_missing_usage(lab):
    req = step()
    calls = lab.count()
    lab.a.fault("lost")
    assert lab.a.post("step", req, 503) == "unavailable"
    lab.b.inspect(req, "UNKNOWN", epoch=2)
    req["operation"]["epoch"] = 2
    assert lab.b.post("step", req, 503) == "unavailable"
    fresh = deepcopy(req)
    fresh["operation"]["operationId"] = uid()
    assert lab.b.post("step", fresh, 409) == "stale_parent"
    assert lab.count() == calls + 1
    assert (
        lab.scalar(
            "SELECT count(*) FROM budget_operation WHERE task_id=%s AND phase='UNKNOWN' "
            "AND call_id IS NOT NULL AND model='deepseek-flash' AND prompt='attractions-v1'",
            req["operation"]["taskId"],
        )
        == 1
    )
    lab.a.fault("no-usage")
    req = step()
    result = lab.a.post("step", req)
    assert result["usage"] == {"inputTokens": None, "outputTokens": None}
    assert lab.b.post("step", req) == result
    lab.a.fault("")
    assert lab.count() == calls + 2


def eventually_count(lab, n):
    for _ in range(160):
        if lab.count() >= n:
            return
        time.sleep(0.05)
    pytest.fail("model call did not arrive")


def test_stop_full_timeout_and_lock(lab):
    a, b = lab.a, lab.b
    a.fault("hang")
    calls = lab.count()
    batch = [step() for _ in range(8)]
    req = batch[0]
    with ThreadPoolExecutor(max_workers=8) as pool:
        futures = [pool.submit(a.post, "step", r, 409) for r in batch]
        eventually_count(lab, calls + 8)
        b.inspect(req, "IN_FLIGHT", epoch=2)
        assert b.post("step", req, 409) == "in_flight"
        assert b.post("stop", bound(req), 409, a.headers) == "wrong_owner"
        assert b.post("stop", bound(req))["delivery"] == "not_running"
        assert a.post("stop", bound(req, 2))["delivery"] == "not_running"
        full = step()
        assert a.post("step", full, 503) == "unavailable"
        a.inspect(full, "NOT_FOUND")
        for r in batch:
            assert a.post("stop", bound(r))["delivery"] == "signalled"
        assert all(f.result() == "in_flight" for f in futures)
    b.inspect(req, "UNKNOWN")
    assert a.post("stop", bound(req))["delivery"] == "not_running"
    timed = step()
    timed["deadlineEpochMs"] = int(time.time() * 1000) + 1200
    assert a.post("step", timed, 504) == "deadline"
    a.fault("")
    b.inspect(timed, "UNKNOWN")
    assert b.post("step", dict(timed, deadlineEpochMs=deadline()), 503) == "unavailable"
    assert a.post("step", full)["outcome"]["type"] == "STEP_DONE"
    assert lab.count() == calls + 10


@pytest.mark.parametrize(
    ("path", "fault"),
    [
        ("start", "before-receipt"),
        ("resume", "before-receipt"),
        ("resume", "after-change"),
        ("resume", "after-receipt"),
        ("step", "after-receipt"),
    ],
)
def test_crash_windows(lab, path, fault):
    calls = lab.count()
    req = step() if path == "step" else start()
    if path == "resume":
        req = resume(lab.a.post("start", req), req["snapshot"], "tickets")
    lab.b.inspect(req, "NOT_FOUND")
    with lab.worker() as worker:
        worker.crash(fault, path, req)
    req["operation"]["epoch"] += 1
    req["deadlineEpochMs"] = deadline()
    old = lab.b.inspect(req, "UNKNOWN" if fault == "after-change" else "FOUND")
    result = lab.b.post(path, req)
    assert not old or result == old
    assert lab.a.inspect(req, "FOUND") == result
    if path == "resume":
        draft = result["outcome"]["draft"]
        assert (draft["draftVersion"], draft["revisionCount"], draft["estimate"]["totalCents"]) == (
            2,
            1,
            97000,
        )
    assert lab.count() == calls + (path == "step")


def test_disconnect_and_quarantine(lab):
    calls = lab.count()
    req = start()
    lab.a.fault("disconnect")
    assert lab.a.post("start", req, 503) == "unavailable"
    lab.a.fault("")
    lab.b.inspect(req, "NOT_FOUND", epoch=2)
    req["operation"]["epoch"] = 2
    wait = lab.b.post("start", req)
    choice = resume(wait, req["snapshot"], "tickets")
    lab.db.execute(
        "DELETE FROM checkpoints WHERE thread_id=%s AND checkpoint_id=%s",
        (req["graph"]["threadId"], wait["checkpointId"]),
    )
    lab.a.inspect(req, "UNKNOWN")
    assert lab.a.post("resume", choice, 409) == "stale_parent"
    assert lab.a.post("start", req, 409) == "stale_parent"
    assert lab.count() == calls


@pytest.mark.parametrize("mode", ["off", "empty"])
def test_v2_no_graph_database(lab, mode):
    with lab.worker(mode) as w:
        if mode == "empty":
            assert not w.http.get(CAP, headers=AUTH).json()["storageReady"]
            assert w.post("start", start(), 503) == "unavailable"
        else:
            assert w.http.post(BASE + "start", headers=AUTH, json=start()).status_code == 404
        snap = start()["snapshot"]
        body = {
            "workflowVersion": "python-v2",
            "schemaVersion": 1,
            "stepId": "CalculateBudget",
            "attempt": 1,
            "deadlineEpochMs": deadline(),
            "taskId": uid(),
            "plan": snap["plan"],
            "state": snap["state"],
        }
        result = w.http.post("/internal/v1/plans/advance", headers=AUTH, json=body).json()
        assert result["state"]["totalCents"] == 99000 and result["state"]["hotelAdjusted"]
        question = {
            "messageId": "9007199254740993",
            "attempt": 1,
            "grant": uid(),
            "model": "qwen",
            "question": "杭州",
            "deadlineMs": deadline(),
            "history": [],
            "summary": "",
            "tripContext": "",
            "tools": [],
            "images": [],
        }
        answer = w.http.post("/internal/v1/chat/stream", headers=AUTH, json=question)
        assert answer.status_code == 200 and "杭州欢迎你" in answer.text


def test_offline_rebuild_requires_verified_history(lab):
    from chufala_ai.budget.identity import Conflict
    from chufala_ai.budget.rebuild import rebuild_wait

    calls = lab.count()
    req = start(80000)
    wait = lab.a.post("start", req)
    choice = resume(wait, req["snapshot"], "lodging")
    second = lab.b.post("resume", choice)
    chain = [
        (wire.StartRequest.model_validate(req), wire.OperationResult.model_validate(wait)),
        (wire.ResumeRequest.model_validate(choice), wire.OperationResult.model_validate(second)),
    ]
    target = wire.GraphRef(
        graphGeneration=2, threadId=uid(), expectedCheckpointId=None, baseDraftVersion=0
    )
    lab.db.execute(
        "DELETE FROM checkpoints WHERE thread_id=%s AND checkpoint_id=%s",
        (req["graph"]["threadId"], wait["checkpointId"]),
    )
    lab.b.inspect(choice, "UNKNOWN")

    def recover(approved):
        return asyncio.run(
            rebuild_wait(lab.env["AI_BUDGET_GRAPH_DSN"], approved, target, 3),
            loop_factory=asyncio.SelectorEventLoop,
        )

    with pytest.raises(Conflict):
        recover(chain[:1])
    bad = deepcopy(chain)
    bad[0][0].snapshot.plan.budgetCents += 1
    with pytest.raises(Conflict):
        recover(bad)
    rebuilt = recover(chain)
    last = rebuilt[-1][1].model_dump(mode="json")
    assert last["outcome"]["draft"] == second["outcome"]["draft"]
    assert last["outcome"]["interruptId"] != second["outcome"]["interruptId"]
    assert lab.a.post("inspect", bound(choice, 4), 409) == "stale_parent"
    assert (
        lab.a.post("start", dict(req, operation=dict(req["operation"], epoch=5)), 409)
        == "stale_parent"
    )
    snap = deepcopy(req["snapshot"])
    snap["state"]["stays"] = [["202"]]
    after = lab.b.post("resume", resume(last, snap, "tickets"))
    assert after["outcome"]["reason"] == "limit"
    assert after["outcome"]["draft"]["estimate"]["totalCents"] == 85000
    assert lab.count() == calls


def test_inspect_only_then_next_operation(lab):
    req = start()
    with lab.worker() as worker:
        worker.crash("before-receipt", "start", req)
    wait = lab.a.inspect(req, "FOUND", epoch=2)
    assert (
        lab.scalar(
            "SELECT phase FROM budget_operation WHERE operation_id=%s",
            req["operation"]["operationId"],
        )
        == "CHECKPOINT"
    )
    choice = resume(wait, req["snapshot"], "lodging")
    assert lab.b.post("resume", choice)["outcome"]["type"] == "READY_TO_SAVE"
    assert lab.a.inspect(req, "FOUND", epoch=4)["outcome"] == wait["outcome"]


def test_missing_intent_or_receipt_cannot_rebill(lab):
    calls = lab.count()
    req = step()
    lab.a.post("step", req)
    lab.db.execute(
        "DELETE FROM budget_operation WHERE operation_id=%s", (req["operation"]["operationId"],)
    )
    lab.b.inspect(req, "UNKNOWN", epoch=2)
    assert lab.b.post("step", req, 503) == "unavailable"
    req["operation"].update(operationId=uid(), epoch=2)
    assert lab.b.post("step", req, 409) == "stale_parent"
    assert lab.count() == calls + 1


def test_worker_lost_after_provider_count(lab):
    req = step()
    calls = lab.count()
    with lab.worker() as w:
        w.crash("during-call", "step", req)
    lab.b.inspect(req, "UNKNOWN", epoch=2)
    req["operation"]["epoch"] = 2
    assert lab.b.post("step", req, 503) == "unavailable"
    assert lab.count() == calls + 1


def test_mismatched_persisted_revision_and_receipt(lab):
    for action in ("revision", "receipt", "proof"):
        req = start()
        wait = lab.a.post("start", req)
        task = req["operation"]["taskId"]
        if action == "revision":
            lab.db.execute("UPDATE budget_task SET revision='retired' WHERE task_id=%s", (task,))
            assert lab.a.post("inspect", bound(req), 409) == "stale_parent"
        else:
            if action == "proof":
                lab.db.execute(
                    "UPDATE budget_operation SET proof='broken' WHERE task_id=%s", (task,)
                )
            else:
                lab.db.execute(
                    "UPDATE budget_operation SET result='{}'::jsonb WHERE task_id=%s", (task,)
                )
            lab.a.inspect(req, "UNKNOWN")
        assert lab.b.post("resume", resume(wait, req["snapshot"], "tickets"), 409) == "stale_parent"


def test_ancestor_receipt_cannot_be_skipped(lab):
    req = start(80000)
    wait = lab.a.post("start", req)
    choice = resume(wait, req["snapshot"], "lodging")
    second = lab.a.post("resume", choice)
    lab.db.execute(
        "UPDATE budget_operation SET result_digest='bad' WHERE operation_id=%s",
        (req["operation"]["operationId"],),
    )
    lab.b.inspect(choice, "UNKNOWN")
    req["snapshot"]["state"]["stays"] = [["202"]]
    final = resume(second, req["snapshot"], "tickets")
    assert lab.b.post("resume", final, 409) == "stale_parent"
