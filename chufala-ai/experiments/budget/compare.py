"""Run deterministic controls and crash tests against a disposable local PostgreSQL."""

import asyncio
import json
import math
import multiprocessing
import os
import sys
import tempfile
from collections import Counter, defaultdict
from pathlib import Path
from time import perf_counter
from unittest.mock import patch

import pgserver
from langgraph.checkpoint.memory import InMemorySaver
from langgraph.checkpoint.postgres.aio import AsyncPostgresSaver
from psycopg import AsyncConnection
from psycopg.types.json import Jsonb

from budget_graph import build, initial, load, plain, recover_review, resume, review, start
from scenarios import answer, offline, snapshot

# Per block: no wait, single choice, second choice + human, lost reply, restart before reply.
CASES = [
    (111000, []),
    (100000, ["lodging"]),
    (80000, ["lodging", "tickets", "accept"]),
    (100000, ["tickets"]),
    (100000, ["tickets"]),
]
COUNT = 100
CRASH_EXIT = 37


def request(i):
    req = snapshot(f"trip-{i}", CASES[i % len(CASES)][0])
    # Twenty price pairs per scenario, including the unchanged shared example.
    offset = i // len(CASES)
    req.state.hotels[1].priceCents = 18000 + offset
    req.state.attractions[2].priceCents = 3000 - offset
    return req


class CountingSaver(AsyncPostgresSaver):
    """Count logical saver writes, not individual SQL statements or WAL bytes."""

    writes = 0

    async def aput(self, *args, **kwargs):
        result = await super().aput(*args, **kwargs)
        self.writes += 1
        return result

    async def aput_writes(self, *args, **kwargs):
        await super().aput_writes(*args, **kwargs)
        self.writes += 1


async def read(conn, task_id):
    rows = await conn.execute("SELECT state FROM control WHERE task_id=%s", (task_id,))
    return (await rows.fetchone())[0]


async def control(conn, req, reply=None):
    if reply is None:
        state = plain(initial(req))
        await conn.execute("INSERT INTO control VALUES (%s, %s)", (req.taskId, Jsonb(state)))
    else:
        previous = await read(conn, req.taskId)
        state = plain(previous, reply)
        if state is previous:
            return state
        await conn.execute(
            "UPDATE control SET state=%s WHERE task_id=%s", (Jsonb(state), req.taskId)
        )
    return await read(conn, req.taskId)


async def compare_step(conn, graph, req, reply=None, reverse=False):
    async def via_graph():
        return await start(graph, req) if reply is None else await resume(graph, req.taskId, reply)

    calls = {"plain": control(conn, req, reply), "graph": via_graph()}
    elapsed, results = {}, {}
    for key in reversed(calls) if reverse else calls:
        begin = perf_counter()
        results[key] = await calls[key]
        elapsed[key] = (perf_counter() - begin) * 1000
    assert results["plain"] == results["graph"], req.taskId
    return results["plain"], elapsed


async def interrupt_batch(uri, pipe):
    async with (
        await AsyncConnection.connect(uri, autocommit=True) as conn,
        CountingSaver.from_conn_string(uri) as saver,
    ):
        graph = build(saver)
        records = {}
        for i in range(COUNT):
            if i % 5 not in (3, 4):
                continue
            req = request(i)
            state, times = await compare_step(conn, graph, req, reverse=i % 2)
            assert state["status"] == "WAITING_CHOICE"
            if i % 5 == 3:
                # Both commits succeed, but no receipt or in-memory state reaches the caller.
                done, delta = await compare_step(conn, graph, req, answer(state, "tickets"), i % 2)
                assert done["version"] == 2
                for key in times:
                    times[key] += delta[key]
            records[i] = times
        writes = saver.writes

        def crash_in_review(state):
            if state["version"] == 2:
                pipe.send((records, writes))
                pipe.close()
                os._exit(CRASH_EXIT)
            return review(state)

        probe = build(saver, review_node=crash_in_review)
        before = await start(probe, snapshot("between-nodes"))
        await resume(probe, "between-nodes", answer(before, "tickets"))
        raise AssertionError("expected interrupted review")


def worker(uri, pipe):
    if sys.platform == "win32":
        asyncio.set_event_loop_policy(asyncio.WindowsSelectorEventLoopPolicy())
    with offline():
        asyncio.run(interrupt_batch(uri, pipe))


def crash(uri):
    ctx = multiprocessing.get_context("spawn")
    reader, writer = ctx.Pipe(duplex=False)
    proc = ctx.Process(target=worker, args=(uri, writer))
    proc.start()
    writer.close()
    try:
        if not reader.poll(120):
            raise TimeoutError("child did not finish the first batch")
        metrics = reader.recv()
        proc.join(15)
        assert proc.exitcode == CRASH_EXIT
        return metrics
    finally:
        reader.close()
        if proc.is_alive():
            proc.terminate()
            proc.join()


def stats(samples):
    return {
        "n": len(samples),
        "p50_ms": round(sorted(samples)[math.ceil(0.50 * len(samples)) - 1], 3),
        "p95_ms": round(sorted(samples)[math.ceil(0.95 * len(samples)) - 1], 3),
        "steady_p95_ms": round(sorted(samples[1:])[math.ceil(0.95 * (len(samples) - 1)) - 1], 3),
    }


async def storage(conn):
    result = {}
    for table in ("control", "checkpoints", "checkpoint_blobs", "checkpoint_writes"):
        # The names are fixed lab schema constants. Compare retained rows, excluding indexes.
        cur = await conn.execute(f"SELECT count(*), sum(pg_column_size(t)) FROM {table} t")
        rows, size = await cur.fetchone()
        result[table] = {"rows": rows, "bytes": size or 0}
    return result


async def memory_comparison():
    samples = defaultdict(list)
    graph = build(InMemorySaver())
    for i in range(COUNT):
        req = request(i)
        t = perf_counter()
        control_state = plain(initial(req))
        replies = []
        steps = [control_state]
        for action in CASES[i % 5][1]:
            reply = answer(control_state, action)
            replies.append(reply)
            control_state = plain(control_state, reply)
            steps.append(control_state)
        samples["plain"].append((perf_counter() - t) * 1000)
        t = perf_counter()
        actual = [await start(graph, req)]
        for reply in replies:
            actual.append(await resume(graph, req.taskId, reply))
        samples["graph"].append((perf_counter() - t) * 1000)
        assert actual == steps
    return {key: stats(values) for key, values in samples.items()}


async def measure(uri):
    async with (
        await AsyncConnection.connect(uri, autocommit=True) as conn,
        CountingSaver.from_conn_string(uri) as saver,
    ):
        begin = perf_counter()
        await conn.execute("CREATE TABLE control (task_id TEXT PRIMARY KEY, state JSONB NOT NULL)")
        bootstrap = {"plain": round((perf_counter() - begin) * 1000, 3)}
        begin = perf_counter()
        await saver.setup()
        graph = build(saver)
        bootstrap["graph"] = round((perf_counter() - begin) * 1000, 3)
        partial, child_writes = await asyncio.to_thread(crash, uri)
        assert len(partial) == 40
        await saver.setup()  # Reopen the populated schema.
        previous = plain(initial(snapshot("between-nodes")))
        reply = answer(previous, "tickets")
        expected = plain(previous, reply)
        with patch("budget_graph.apply_change", side_effect=AssertionError("repeated change")):
            recovered = await recover_review(graph, "between-nodes", reply)
            assert recovered == expected
            assert await resume(graph, "between-nodes", reply) == expected
        await saver.adelete_thread("between-nodes")
        saver.writes = 0
        totals, outcomes = defaultdict(list), Counter()
        plain_writes = 0
        for i in range(COUNT):
            req = request(i)
            actions = CASES[i % 5][1]
            plain_writes += 1 + len(actions)
            if i in partial:
                times = partial[i]
                # Recreate the sent decision from the fixed script, never from the new head.
                before = plain(initial(req))
                if i % 5 == 4:
                    assert await load(graph, req.taskId) == await read(conn, req.taskId) == before
                replies = [answer(before, actions[0])]
            else:
                before, times = await compare_step(conn, graph, req, reverse=i % 2)
                replies = []
            state = before
            for action in actions:
                reply = replies[0] if replies else answer(state, action)
                writes = saver.writes
                state, delta = await compare_step(conn, graph, req, reply, i % 2)
                if i % 5 == 3:
                    assert saver.writes == writes  # Lost response, no second transition.
                for key in times:
                    times[key] += delta[key]
            assert state["status"] == "READY_TO_SAVE"
            assert state["version"] == 1 + sum(a != "accept" for a in actions)
            offset = i // len(CASES)
            expected_total = [
                111000,
                99000 + offset,
                85000 - offset,
                97000 - 2 * offset,
                97000 - 2 * offset,
            ]
            assert state["budget"]["totalCents"] == expected_total[i % len(CASES)]
            outcomes[state["reason"]] += 1
            for key in times:
                totals[key].append(times[key])
        sizes = await storage(conn)
        writes = child_writes + saver.writes
        for i in range(COUNT):
            await saver.adelete_thread(request(i).taskId)
        await conn.execute("DELETE FROM control")
        assert all(record["rows"] == 0 for record in (await storage(conn)).values())
        return {
            "outcomes": outcomes,
            "restart_before_reply": 20,
            "restart_after_reply": 20,
            "restart_before_review": 1,
            "extra_model_calls": 0,
            "bootstrap_ms": bootstrap,
            "postgres": {key: stats(values) for key, values in totals.items()},
            "first_task_ms": {key: round(values[0], 3) for key, values in totals.items()},
            "writes": {"plain": plain_writes, "graph": writes},
            "retained": sizes,
            "cleaned": True,
        }


def main():
    if not __debug__:
        raise RuntimeError("Assertions must be enabled")
    if hasattr(os, "geteuid") and os.geteuid() == 0:
        raise RuntimeError("Use an unprivileged user with pgserver")
    if sys.platform == "win32":
        asyncio.set_event_loop_policy(asyncio.WindowsSelectorEventLoopPolicy())
    # The harness always creates its own database, never inherit an external target.
    for name in list(os.environ):
        if name.startswith("PG"):
            del os.environ[name]
    with offline():
        memory = asyncio.run(memory_comparison())
        with (
            tempfile.TemporaryDirectory(prefix="budget-") as tmp,
            pgserver.get_server(Path(tmp) / "pg") as server,
        ):
            result = asyncio.run(measure(server.get_uri()))
    print(json.dumps({"memory": memory, **result}, indent=2))


if __name__ == "__main__":
    main()
