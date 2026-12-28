"""Tests run only inside the isolated experiment environment."""

import asyncio
from unittest.mock import patch

import pytest
from langgraph.checkpoint.memory import InMemorySaver

from budget_graph import MAX_REVISIONS, build, initial, load, plain, recover_review, resume, start
from scenarios import answer, offline, snapshot


@pytest.mark.parametrize(
    "limit,missing,actions,versions,totals,reason",
    [
        (111000, False, [], [1], [111000], "within_estimate"),
        (100000, False, ["tickets"], [1, 2], [111000, 97000], "within_estimate"),
        (100000, False, ["lodging"], [1, 2], [111000, 99000], "within_estimate"),
        (
            85000,
            False,
            ["tickets", "lodging"],
            [1, 2, 3],
            [111000, 97000, 85000],
            "within_estimate",
        ),
        (
            80000,
            False,
            ["lodging", "tickets", "accept"],
            [1, 2, 3, 3],
            [111000, 99000, 85000, 85000],
            "accepted",
        ),
        (100000, True, ["accept"], [1, 1], [81000, 81000], "accepted"),
    ],
)
def test_replay(limit, missing, actions, versions, totals, reason):
    async def run():
        saver = InMemorySaver()
        req = snapshot("trip", limit, missing)
        control = plain(initial(req))
        state = await start(build(saver), req)
        assert state == control
        states = [state]
        for action in actions:
            assert state["status"].startswith("WAITING")
            reply = answer(state, action)
            control = plain(control, reply)
            state = await resume(build(saver), "trip", reply)
            assert state == control
            states.append(state)
            assert await resume(build(saver), "trip", reply) == state
        assert [s["version"] for s in states] == versions
        assert [s["budget"]["totalCents"] for s in states] == totals
        assert state["reason"] == reason and state["status"] == "READY_TO_SAVE"
        if missing:
            assert states[0]["status"] == "WAITING_FINAL"
            assert states[0]["reason"] == "missing"
            assert states[0]["budget"]["missing"] == ["第1晚房价"]
        if limit == 80000:
            assert states[-2]["status"] == "WAITING_FINAL"
            assert states[-2]["reason"] == "limit"
            assert states[-2]["version"] == 1 + MAX_REVISIONS

    with offline():
        asyncio.run(run())


def test_reject_stale_mismatched_and_repeated_answers_before_resume():
    async def run():
        graph = build(InMemorySaver())
        one = await start(graph, snapshot("one", 80000))
        other = await start(graph, snapshot("other"))
        with pytest.raises(ValueError, match="existing task"):
            await start(graph, snapshot("one"))
        with pytest.raises(ValueError, match="unknown task"):
            await load(graph, "absent")
        first = answer(one, "lodging")
        with (
            patch("budget_graph.GRAPH_REVISION", "incompatible"),
            pytest.raises(ValueError, match="unsupported revision"),
        ):
            await resume(graph, "one", first)
        with pytest.raises(ValueError, match="cannot confirm substitution"):
            await recover_review(graph, "one", first)
        second = await resume(graph, "one", first)
        with pytest.raises(ValueError, match="request conflict"):
            await resume(graph, "one", answer(one, "tickets"))
        with pytest.raises(ValueError, match="stale choice"):
            await resume(graph, "one", first.model_copy(update={"request_id": "late"}))
        with pytest.raises(ValueError, match="stale choice"):
            await resume(graph, "other", first)
        assert await load(graph, "other") == other
        assert await load(graph, "one") == second
        final = await resume(graph, "one", answer(second, "tickets"))
        with pytest.raises(ValueError, match="invalid action"):
            await resume(graph, "one", answer(final, "lodging"))
        assert await resume(graph, "one", first) == final

    with offline():
        asyncio.run(run())


def test_no_feasible_change_returns_control_to_user():
    req = snapshot("none", 0)
    req.plan.constraints.mustVisit.append("江南展馆")
    req.state.hotels[1].priceCents = None
    state = asyncio.run(start(build(InMemorySaver()), req))
    assert state["reason"] == "no_savings"
    assert state["status"] == "WAITING_FINAL"
    assert state["choices"] == []
