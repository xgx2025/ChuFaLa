"""Real page login, process failure windows and cross-store audit for the P7 gate."""

import json
import os
import subprocess as sp
import time
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from typing import Any
from uuid import UUID

import httpx
from budget_cluster import HOST, Cluster, stop
from budget_http import uid
from fixtures import M0, ROOT

API = "/agent/interactive-plans"
FORM = json.loads((M0.parent / "budget/contract/public.json").read_text(encoding="utf8"))["create"][
    "body"
]


def form(amount: float = 1000):
    return dict(FORM, requestId=uid(), plan=dict(FORM["plan"], budget=amount))


def pick(view, index=1):
    return {
        "requestId": uid(),
        "confirmed": True,
        "interactionId": view["interactionId"],
        "optionId": view["options"][index]["optionId"],
        "baseDraftVersion": view["draftVersion"],
    }


class Replay:
    def __init__(self, cluster):
        self.c = cluster
        self.lab = cluster.lab
        self.sql = cluster.query
        self.links = cluster.links
        self.client = cluster.stack.enter_context(httpx.Client(trust_env=False, timeout=18))
        self.waits = 0
        self.elapsed = []

    def request(
        self,
        path="",
        code=200,
        *,
        user: int | None = 17,
        node=0,
        method="GET",
        data=None,
        headers=None,
    ) -> Any:
        head = dict(headers or {})
        if user:
            head["Authorization"] = (self.c.path / f"session-{user}").read_text()
        url = f"http://{HOST}:{self.c.ports[node]}" + (
            path if path.startswith("/agent/") else API + path
        )
        res = self.client.request(method, url, headers=head, json=data)
        assert res.status_code == code, (method, path[:8], user, res.status_code, code)
        if code >= 400:
            return None
        if path.startswith("/agent/progress/"):
            assert res.text.count("event:complete") == 1
            return res.text
        if path.endswith("/events"):
            return [
                json.loads(line[5:]) for line in res.text.splitlines() if line.startswith("data:")
            ]
        assert res.json()["code"] == 0, res.json()["code"]
        return res.json()["data"]

    def create(self, user=17, amount=1000, body=None, node=0):
        result = self.request(
            method="POST", data=body or form(amount), code=202, user=user, node=node
        )
        return str(UUID(result["taskId"]))

    def decide(self, task, decision, user=17, code=202, node=0):
        return self.request(
            "/" + task + "/decisions", code, user=user, node=node, method="POST", data=decision
        )

    def view(self, task, expected, user=17, node=1):
        path = "/" + task
        end = time.monotonic() + 22
        while True:
            view = self.request(path, user=user, node=node)
            if view["status"] == expected:
                break
            assert view["status"] in ("QUEUED", "RUNNING", "SAVING") and time.monotonic() < end, (
                task[:8],
                view["stage"],
                view["status"],
                expected,
            )
            time.sleep(0.12)
        assert view["taskId"] == task
        if expected not in ("RUNNING", "SAVING"):
            stream = self.request(
                path + "/events", user=user, node=node, headers={"Last-Event-ID": "0"}
            )
            assert stream[-1] == view
            assert [int(v["eventSeq"]) for v in stream] == list(range(1, int(view["eventSeq"]) + 1))
        self.audit(task, expected, user)
        return view

    def audit(self, task, state, user=17):
        task = str(UUID(task))
        row = self.sql(f"""SELECT CONCAT_WS('|',status,user_id,epoch,LEFT(current_operation_id,8),
            draft_version,event_seq,COALESCE(LEFT(snapshot_digest,12),'-'),
            COALESCE((SELECT LEFT(content_digest,12) FROM plan_run_draft d
              WHERE d.task_id=r.task_id AND d.draft_version=r.draft_version),'-'),
            (SELECT COUNT(*) FROM plan_run_draft d WHERE d.task_id=r.task_id),
            (SELECT COUNT(*) FROM plan_run_event e WHERE e.task_id=r.task_id),
            (SELECT COUNT(*) FROM plan_history h WHERE h.task_id=r.task_id AND h.user_id=r.user_id),
            (SELECT COUNT(*) FROM plan_run_event e WHERE e.task_id=r.task_id AND event_kind='complete'))
            FROM plan_run r WHERE task_id='{task}' AND workflow_version='budget-lg-v1'
            AND schema_version=2 AND graph_revision='budget-pilot-2'""").split("|")
        assert row[:2] == [state, str(user)] and row[4:6] == row[8:10], row
        assert row[10:] == [str(int(state == "COMPLETED"))] * 2
        print("P7 task", task[:8], *row[:8], "history", row[10], flush=True)

    def probe(self, step):
        if step == "ordinary":
            assert self.sql("SELECT COUNT(*) FROM plan_run") == "0"
            assert self.sql("SELECT COUNT(*) FROM plan_history WHERE user_id=17") == "1"
            self.c.flags(True)
            return
        task = self.sql("SELECT task_id FROM plan_run ORDER BY created_at DESC LIMIT 1")
        if step == "stop-owner":
            self.origin_task = task
            self.first_card = self.request("/" + task)
            operation = self.sql(
                f"SELECT current_operation_id FROM plan_run WHERE task_id='{task}'"
            )
            (owner,) = [
                i
                for i, action, op, _, code in self.links.calls
                if action == "start" and op == operation and code == 200
            ]
            self.links.targets[owner] = 1 - owner
            stop(self.c.workers[owner].proc)
            self.owner = owner
            print("T7 stopped d1 Python", owner, flush=True)
        elif step == "price":
            self.sql("UPDATE room SET price=180 WHERE id=301")
        elif step == "off":
            self.c.flags(False)
        elif step == "expire":
            self.sql(f"""UPDATE plan_run r JOIN plan_run_interaction i USING(interaction_id)
                         SET r.expires_at=1,i.expires_at=1 WHERE r.task_id='{task}'""")
        else:
            state = {
                "wait": "WAITING_CHOICE",
                "saved": "COMPLETED",
                "cancelled": "CANCELLED",
                "expired": "EXPIRED",
                "final": "WAITING_FINAL",
            }[step]
            self.audit(task, state)
            if step == "wait":
                self.waits += 1
            if step == "saved" and self.waits == 2:
                self.edited = str(
                    int(self.sql(f"SELECT plan_id FROM plan_run WHERE task_id='{task}'"))
                )
                old = self.c.restart_python(self.owner)
                worker = self.c.workers[self.owner]
                assert worker.headers != old
                self.links.targets[self.owner] = self.owner

    def browser(self, rollback=None):
        args = [
            self.c.env["CHUFALA_TEST_BROWSER_PYTHON"],
            "-B",
            "-X",
            "utf8",
            "tests/budget_browser.py",
            "--live",
            str(rollback or self.c.ports[0]),
        ]
        env = dict(
            os.environ, BUDGET_FIXTURE_DIR=str(self.c.path), BUDGET_FIXTURE_PASSWORD=self.c.password
        )
        if rollback:
            args.append("--rollback")
            env["BUDGET_EDITED_PLAN"] = self.edited
        else:
            args.extend(["--peer", str(self.c.ports[1])])
        proc = sp.Popen(args, cwd=ROOT.parent / "chufala-frontend", env=env)
        try:
            end = time.monotonic() + 220
            path = self.c.path / "probe"
            while proc.poll() is None:
                assert time.monotonic() < end
                if path.exists():
                    self.probe(path.read_text())
                    path.unlink()
                time.sleep(0.05)
            assert proc.returncode == 0
        finally:
            stop(proc)
        if not rollback:
            assert self.lab.count() == 7 and self.waits == 6
            assert self.sql("SELECT COUNT(*) FROM plan_history WHERE user_id=17") == "5"
            # Reproduce the phone's lost 202 using the original request key, then attempt
            # the stale desktop alternative after the itinerary has already been edited.
            task = self.origin_task
            key, oid = self.sql(f"""SELECT request_id,operation_id FROM plan_run_operation
                     WHERE task_id='{task}' AND action='CHOOSE'""").split()
            retry = dict(pick(self.first_card), requestId=key)
            assert self.decide(task, retry, node=1)["operationId"] == oid
            self.decide(task, pick(self.first_card, 0), code=409)
            assert self.request("/agent/plan/" + self.edited)["version"] == 2
            assert self.request("/agent/plan/" + self.edited + "/versions/1")["version"] == 1
            self.audit(task, "COMPLETED")
            self.sql("UPDATE room SET price=300 WHERE id=301")
            self.c.flags(True)

    def ownership(self):
        calls = self.lab.count()
        self.request(user=None, code=401)
        for extra in ("owner", "price", "candidates", "graphRevision"):
            self.request(method="POST", data={**form(), extra: "x"}, code=422)
        for total in (-1, 1.111):
            self.request(method="POST", data=form(total), code=422)
        self.request(method="POST", data=form(), code=409, headers={"X-Preference-Revision": uid()})
        assert self.lab.count() == calls
        body = form()
        task = self.create(body=body)
        assert self.create(body=body, node=1) == task
        view = self.view(task, "WAITING_CHOICE")
        assert view["estimate"]["totalCents"] == 111000
        assert [v["estimatedCents"] for v in view["options"]] == [99000, 97000]
        decision = pick(view)
        self.request("/" + task, 404, user=18)
        self.request("/" + task + "/events", 404, user=18)
        self.request("/" + task, 404, method="DELETE", headers={"Idempotency-Key": uid()}, user=18)
        self.decide(task, decision, 18, 404)
        assert self.request(user=18)["items"] == []
        assert self.request("/" + task) == view
        with ThreadPoolExecutor(20) as pool:
            receipts = list(pool.map(lambda i: self.decide(task, decision, node=i % 2), range(20)))
        assert all(r == receipts[0] for r in receipts)
        result = self.view(task, "COMPLETED")
        assert result["draftVersion"] == 2
        assert self.decide(task, decision) == receipts[0]
        self.decide(task, pick(view, 0), code=409)
        self.decide(task, dict(decision, optionId=view["options"][0]["optionId"]), code=409)
        self.request("/agent/plan/" + result["planId"], code=404, user=18)
        assert self.request("/agent/plan/" + result["planId"])["budgetSummary"]["total"] == 970
        for cursor in (result["eventSeq"], "999999999999999999999999"):
            assert self.request("/" + task + "/events", headers={"Last-Event-ID": cursor}) == [
                result
            ]
        assert self.lab.count() == calls + 1
        print("T2/T4/T5/T10 auth, two JVM 20-way decision and replay passed", flush=True)


def run(lab, env):
    with ExitStack() as stack:
        c = Cluster(lab, env, stack)
        try:
            c.prepare()
            replay = Replay(c)
            replay.browser()
            replay.ownership()
            from budget_faults import exercise

            exercise(replay)
        except BaseException:
            for path in c.path.glob("*.log"):
                for line in path.read_text(encoding="utf8", errors="replace").splitlines()[-80:]:
                    for marker in ("budget op=", "budget task=", "budget stop op="):
                        if marker in line:
                            print(path.name, marker + line.split(marker, 1)[1][:120])
                    if "Caused by: " in line:
                        print(path.name, line.split("Caused by: ")[1].split(":")[0][:100])
            raise
