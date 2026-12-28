"""Failures are injected at transport, subprocess or disposable database boundaries only."""

import json
import threading
import time
from copy import deepcopy

import psycopg
from budget_cluster import stop
from budget_dual import form, pick
from budget_http import AUTH, CAP, bound, sign, uid
from psycopg import sql


def expire(r, gate):
    op = gate.wait()
    assert (
        r.sql(f"""UPDATE plan_run SET lease_until=1 WHERE task_id='{op["taskId"]}'
        AND current_operation_id='{op["operationId"]}' AND epoch={int(op["epoch"])}
        AND status='RUNNING'; SELECT ROW_COUNT()""")
        == "1"
    )


def resume_window(r, case):
    calls = r.lab.count()
    task = r.create()
    view = r.view(task, "WAITING_CHOICE")
    choice = pick(view)
    phase = {"before-send": "before", "before-receipt": "lost", "late": "after"}[case]
    gate = r.links.arm("resume", phase)
    if phase == "lost":
        for w in r.c.workers:
            w.fault(case)
    receipt = r.decide(task, choice)
    op = gate.wait()
    oid = receipt["operationId"]
    assert oid == op["operationId"] and op["taskId"] == task
    node = gate.node
    peer = 1 - node
    graph = gate.data["graph"]
    proof = r.sql(f"""SELECT CONCAT(input_digest, SHA2(CAST(checked_json AS CHAR),256),
        SHA2(CAST(parent_json AS CHAR),256)) FROM plan_run_operation WHERE operation_id='{oid}'""")
    assert proof.startswith(op["inputDigest"]) and len(proof) == 192
    if phase != "after":
        stop(r.c.java[node])
        gate.open(drop=True)
    if phase == "before":
        assert not r.lab.scalar("SELECT count(*) FROM budget_operation WHERE operation_id=%s", oid)
        r.c.start_java(node)
        r.c.check_java(node)
        # Both schedulers have read the expired key before either can claim.
        r.links.race = threading.Barrier(2, action=lambda: setattr(r.links, "race", None))
    if phase == "lost":
        assert r.c.workers[node].proc.wait(5) == 37
        r.c.workers[peer].fault("")
        assert (
            r.lab.scalar("SELECT phase FROM budget_operation WHERE operation_id=%s", oid)
            == "CHECKPOINT"
        )
    start = time.monotonic()
    expire(r, gate)
    done = r.view(task, "COMPLETED", node=peer)
    r.elapsed.append(round((time.monotonic() - start) * 1000))
    if phase == "after":
        assert gate.status == 200
        gate.open()
        time.sleep(0.6)
        assert r.request("/" + task) == done
    if phase == "lost":
        old = r.c.restart_python(node)
        replacement = r.c.workers[node]
        for path, body in (("stop", bound(gate.data)), ("resume", gate.data)):
            assert replacement.post(path, body, 409, old) == "wrong_owner"
        r.c.start_java(node)
        r.c.check_java(node)
    if phase == "before":
        assert r.links.contenders == {0, 1}
        assert r.c.workers[node].post("resume", gate.data, 409) == "stale_parent"
    assert r.decide(task, choice, node=peer) == receipt
    assert done["draftVersion"] == 2
    assert (
        r.sql(f"""SELECT CONCAT(input_digest, SHA2(CAST(checked_json AS CHAR),256),
        SHA2(CAST(parent_json AS CHAR),256)) FROM plan_run_operation WHERE operation_id='{oid}'
        AND retries=1 AND phase='DONE'""")
        == proof
    )
    assert (
        r.sql(f"""SELECT COUNT(*) FROM plan_run_interaction WHERE task_id='{task}'
                      AND status='CONSUMED' AND consumed_operation_id='{oid}'""")
        == "1"
    )
    assert r.request("/agent/plan/" + done["planId"])["budgetSummary"]["total"] == 970
    assert (
        r.lab.scalar(
            """SELECT count(*) FROM budget_operation o JOIN budget_task t USING(task_id)
        WHERE o.operation_id=%s AND o.input_digest=%s AND o.graph_ref=%s::jsonb
        AND t.head_id=o.checkpoint_id AND t.thread_id=%s""",
            oid,
            op["inputDigest"],
            json.dumps(graph),
            graph["threadId"],
        )
        == 1
    )
    inspected = [
        (i, epoch)
        for i, action, operation, epoch, code in r.links.calls
        if action == "inspect" and operation == oid and code == 200
    ]
    assert len(inspected) == 1 and inspected[0][1] == op["epoch"] + 1
    assert phase == "before" or inspected[0][0] == peer
    assert len([1 for _, a, o, _, _ in r.links.calls if a == "resume" and o == oid]) == (
        phase != "lost"
    )
    assert r.lab.count() == calls + 1
    print(
        "T7/T8",
        case,
        "original op",
        oid[:8],
        "epoch",
        op["epoch"],
        "to",
        inspected[0][1],
        "recover ms",
        r.elapsed[-1],
        flush=True,
    )


def calls_and_stop(r):
    before = r.lab.count()
    gate = r.links.arm("PlanItinerary")
    task = r.create()
    op = gate.wait()
    assert gate.status == 200 and op["taskId"] == task
    assert (
        r.lab.scalar("SELECT phase FROM budget_operation WHERE operation_id=%s", op["operationId"])
        == "DONE"
    )
    gate.open(drop=True)
    view = r.view(task, "WAITING_CHOICE")
    assert any(
        a == "inspect" and oid == op["operationId"] and status == 200
        for _, a, oid, _, status in r.links.calls
    )
    r.decide(task, pick(view, 0))
    r.view(task, "COMPLETED")
    assert r.lab.count() == before + 1
    # A real call is active while B receives the stop intended for A. No routing retry.
    for w in r.c.workers:
        w.fault("hang")
    gate = r.links.arm("PlanItinerary", "before")
    task = r.create()
    op = gate.wait()
    node = gate.node
    gate.open()
    for _ in range(100):
        if r.lab.count() == before + 2:
            break
        time.sleep(0.05)
    assert r.lab.count() == before + 2
    w, other = r.c.workers[node], r.c.workers[1 - node]
    req = bound(gate.data)
    assert other.post("stop", req, 409, w.headers) == "wrong_owner"
    assert other.post("stop", req)["delivery"] == "not_running"
    assert w.post("stop", bound(gate.data, op["epoch"] - 1))["delivery"] == "not_running"
    w.inspect(gate.data, "IN_FLIGHT")
    r.links.targets[node] = 1 - node
    try:
        r.request("/" + task, method="DELETE", headers={"Idempotency-Key": uid()}, node=node)
    finally:
        r.links.targets[node] = node
    assert any(
        a == "stop" and oid == op["operationId"] and status == 409
        for _, a, oid, _, status in r.links.calls
    )
    assert w.post("stop", req)["delivery"] == "signalled"
    for worker in r.c.workers:
        worker.fault("")
    r.view(task, "CANCELLED")
    print("T7/T9: saved model reply reused, wrong stop unconfirmed, original signalled", flush=True)


def trade(r, schema=None):
    for table in (
        "attraction_order",
        "ticket_order_item",
        "hotel_booking_request",
        "hotel_order",
        "pay_record",
        "vip_payment_record",
        "voucher_order",
        "room_daily_stock",
    ):
        assert r.c.query("SELECT COUNT(*) FROM " + table, schema) == "0", table
    assert r.c.query("SELECT SUM(stock) FROM room", schema) == "16"


def rollback(r):
    # Three distinct authenticated owners. The failing INSERT leaves a real frozen SAVING
    # transaction for both schedulers to retry without ever editing its proof.
    waiting = r.create(18)
    card = r.view(waiting, "WAITING_CHOICE", 18)
    saving = r.create(19)
    other = r.view(saving, "WAITING_CHOICE", 19)
    gate = r.links.arm("start", "before")
    active = r.create(20)
    assert gate.wait()["taskId"] == active
    r.sql("""CREATE TRIGGER reject_save BEFORE INSERT ON plan_history FOR EACH ROW
             SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='disposable save outage'""")
    decision = pick(other, 0)
    receipt = r.decide(saving, decision, 19)
    r.view(saving, "SAVING", 19)
    r.view(active, "RUNNING", 20)
    r.view(waiting, "WAITING_CHOICE", 18)
    start = time.monotonic()
    r.c.flags(False)
    for node in (0, 1):
        cap = r.request("/capabilities", node=node, user=21)
        assert not cap["canCreate"] and cap["canResume"]
        r.request(code=403, method="POST", data=form(), user=21, node=node)
    r.request("/" + saving, 409, method="DELETE", user=19, headers={"Idempotency-Key": uid()})
    r.decide(waiting, pick(card), user=19, code=404)
    assert r.request("/" + waiting, user=18) == card
    # Disable new PostgreSQL connections on this ephemeral database. Existing audit
    # connection remains usable. No application runs DDL or silently reinitializes.
    name = sql.Identifier(r.lab.db.info.dbname)
    db = r.c.stack.enter_context(
        psycopg.connect(r.lab.env["AI_BUDGET_GRAPH_DSN"], dbname="template1", autocommit=True)
    )
    db.execute(sql.SQL("ALTER DATABASE {} ALLOW_CONNECTIONS false").format(name))
    try:
        for w in r.c.workers:
            assert not w.http.get(CAP, headers=AUTH).json()["storageReady"]
        assert not r.request("/capabilities")["canResume"]
        r.decide(waiting, pick(card), user=18, code=503)
        assert r.request("/" + waiting, user=18) == card
        r.sql("DROP TRIGGER reject_save")
        r.view(saving, "COMPLETED", 19)
        assert r.decide(saving, decision, 19) == receipt
        calls = r.lab.count()
        ordinary = r.request("/agent/plan", user=21, method="POST", data=form()["plan"])
        r.request("/agent/progress/" + ordinary, user=21, node=1)
        result = r.request("/agent/plan/task/" + ordinary, user=21)
        assert result["budgetSummary"]["total"] == 990 and r.lab.count() == calls + 1
        print("T12 graph offline, ordinary v2 saved 990 across JVMs", flush=True)
    finally:
        db.execute(sql.SQL("ALTER DATABASE {} ALLOW_CONNECTIONS true").format(name))
    db.close()
    gate.open()
    r.view(active, "WAITING_CHOICE", 20)
    r.request("/" + active, method="DELETE", headers={"Idempotency-Key": uid()}, user=20)
    r.view(active, "CANCELLED", 20)
    r.decide(waiting, pick(card), user=18)
    r.view(waiting, "COMPLETED", 18)
    assert r.sql("SELECT COUNT(*) FROM plan_run WHERE active_user_id IS NOT NULL") == "0"
    assert r.sql("SELECT COUNT(*) FROM plan_run WHERE user_id=21") == "0"
    assert r.sql("SELECT COUNT(*) FROM plan_run_admission WHERE pending_task_id IS NOT NULL") == "0"
    print("T12 off to drain ms", round((time.monotonic() - start) * 1000), flush=True)
    r.c.flags(False, False)
    r.c.backup_graph()
    schema = r.c.backup("_after")
    # Compare original receipts, edit history and materialized events, not just table counts.
    for table in (
        "plan_run_operation",
        "plan_run_draft",
        "plan_run_event",
        "plan_history",
        "plan_version",
    ):
        check = "SELECT * FROM " + table + " ORDER BY 1,2"
        assert r.sql(check) == r.c.query(check, schema)
    start = time.monotonic()
    address, java, old = r.c.old_process(schema)
    try:
        count = int(r.c.query("SELECT COUNT(*) FROM plan_history", schema))
        r.browser(address)
        assert (r.c.path / "legacy-calls").read_text().splitlines() == ["1"]
        assert int(r.c.query("SELECT COUNT(*) FROM plan_history", schema)) == count + 1
        assert r.sql("SELECT * FROM plan_run_operation ORDER BY 1") == r.c.query(
            "SELECT * FROM plan_run_operation ORDER BY 1", schema
        )
        trade(r, schema)
    finally:
        stop(java)
        stop(old)
    print(
        "T12 restored old processes and ordinary v2 incl build ms",
        round((time.monotonic() - start) * 1000),
        flush=True,
    )
    r.c.flags(True)


def exercise(r):
    for case in ("before-send", "late", "before-receipt"):
        resume_window(r, case)
    calls_and_stop(r)
    rollback(r)
    uncertain(r)
    trade(r)
    report(r)


def uncertain(r):
    calls = r.lab.count()
    bad = form()
    bad["plan"].update(destination="无候选测试城", constraints={})
    missing = r.create(21, body=bad)
    r.view(missing, "FAILED", 21)
    assert r.lab.count() == calls
    for worker in r.c.workers:
        worker.fault("lost")
    lost = r.create(20)
    r.view(lost, "RECONCILING", 20)
    assert (
        r.lab.scalar(
            """SELECT count(*) FROM budget_operation WHERE task_id=%s
        AND call_id IS NOT NULL AND phase='UNKNOWN'""",
            lost,
        )
        == 1
    )
    for worker in r.c.workers:
        worker.fault("")
    # Hold the exact accepted request before dispatch. Delete only this disposable head,
    # restore its original bytes and verify the missing parent never advanced either store.
    task = r.create(18)
    view = r.view(task, "WAITING_CHOICE", 18)
    gate = r.links.arm("resume", "before")
    decision = pick(view)
    receipt = r.decide(task, decision, 18)
    assert gate.wait()["operationId"] == receipt["operationId"]
    graph = gate.data["graph"]
    db = r.c.db
    params = (graph["threadId"], graph["expectedCheckpointId"])
    db.execute(
        """CREATE TEMP TABLE saved_head AS SELECT * FROM checkpoints
                  WHERE thread_id=%s AND checkpoint_id=%s""",
        params,
    )
    assert (
        db.execute(
            "DELETE FROM checkpoints WHERE thread_id=%s AND checkpoint_id=%s", params
        ).rowcount
        == 1
    )
    try:
        gate.open()
        assert r.view(task, "RECONCILING", 18)["draftVersion"] == 1
    finally:
        assert db.execute("INSERT INTO checkpoints SELECT * FROM saved_head").rowcount == 1
    assert r.decide(task, decision, 18) == receipt
    assert r.c.workers[1].inspect(gate.data, "NOT_FOUND") is None
    for key, value in (("expectedCheckpointId", "wrong"), ("graphGeneration", 2)):
        forged = deepcopy(gate.data)
        forged["graph"][key] = value
        assert r.c.workers[0].post("resume", sign(forged), 409) == "stale_parent"
    assert r.lab.count() == calls + 2
    r.view(lost, "RECONCILING", 20)
    print("T8/T9 missing head, retained choice, no candidates, UNKNOWN without resend", flush=True)


def report(r):
    from budget_cluster import BACKEND

    from chufala_ai.report import times

    def stats(query):
        return times([{"ms": int(v)} for v in r.sql(query).splitlines()], "ms")

    states = r.sql("SELECT status,COUNT(*) FROM plan_run GROUP BY status ORDER BY status")
    inspection = r.sql((BACKEND / "db/inspection/plan_run.sql").read_bytes())
    assert inspection.splitlines()[-3:] == ["0", "0", "0"]
    print("inspection\n" + inspection)
    print("P7 synthetic only, prices unknown, states\n" + states)
    print(
        "ms first choice",
        stats("""SELECT MIN(e.created_at)-MIN(r.created_at) FROM plan_run r
        JOIN plan_run_event e USING(task_id) WHERE e.event_kind='choice_required' GROUP BY task_id"""),
    )
    print(
        "ms decisions",
        stats("""SELECT MIN(b.created_at)-MIN(a.created_at)
        FROM plan_run_event a JOIN plan_run_event b ON a.task_id=b.task_id AND b.seq>a.seq
        WHERE a.event_kind='decision_accepted' AND b.event_kind IN ('choice_required','complete')
        GROUP BY a.task_id,a.seq"""),
    )
    for key in ("active_ms", "waited_ms", "updated_at-created_at"):
        print(key, stats("SELECT " + key + " FROM plan_run WHERE status='COMPLETED'"))
    print("lease expiry to verified", r.elapsed)
    for stage in sorted({k for k, _ in r.links.timings}):
        print(
            "upstream ms",
            stage,
            times([{"ms": ms} for k, ms in r.links.timings if k == stage], "ms"),
        )
    print(
        "queue ms",
        stats("""SELECT b.created_at-a.created_at FROM plan_run_event a
        JOIN plan_run_event b ON b.task_id=a.task_id AND b.seq=a.seq+1
        WHERE a.payload->>'$.data.status'='QUEUED' AND b.payload->>'$.data.status'='RUNNING'"""),
    )
    print(
        "save ms",
        stats("""SELECT b.created_at-a.created_at FROM plan_run_event a
        JOIN plan_run_event b ON b.task_id=a.task_id AND b.seq=a.seq+1
        WHERE a.payload->>'$.data.status'='SAVING' AND b.event_kind='complete'"""),
    )
    print(
        "graph phases",
        r.c.db.execute("SELECT phase,count(*) FROM budget_operation GROUP BY phase").fetchall(),
    )
    counts = r.c.db.execute("""SELECT COUNT(*), COUNT(DISTINCT task_id), COUNT(DISTINCT call_id),
        COUNT(result->'usage'->>'inputTokens') FROM budget_operation WHERE call_id IS NOT NULL""").fetchone()
    assert counts and counts[0] == counts[1] == counts[2] == r.lab.count() - 2
    print("provider calls, tasks, call ids, usage", counts, "plus current v2 2 and rollback 1")
    assert (
        r.sql("""SELECT COUNT(*) FROM plan_run r LEFT JOIN plan_history h USING(task_id)
        WHERE (r.status='COMPLETED') <> (h.id IS NOT NULL)
        OR h.id<>r.plan_id OR h.user_id<>r.user_id""")
        == "0"
    )
    assert r.sql("SELECT COUNT(*) FROM plan_run_event WHERE NOT deliverable") == "0"
    print(
        "logical operations, decisions, accepted events, completions",
        r.sql("""SELECT (SELECT COUNT(*) FROM plan_run_operation),
              (SELECT COUNT(*) FROM plan_run_operation WHERE action='CHOOSE'),
              SUM(event_kind='decision_accepted'), SUM(event_kind='complete') FROM plan_run_event"""),
    )
    print("P7 dual browser gate passed", flush=True)
