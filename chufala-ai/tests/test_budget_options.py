import pytest
from fixtures import budget_sample

from chufala_ai.api.advance import Advance
from chufala_ai.planning.budget_options import apply_change, options
from chufala_ai.planning.timetable import schedule
from chufala_ai.planning.workflow import estimate


def snapshot() -> Advance:
    case = budget_sample()
    return Advance.model_validate(
        {
            "taskId": "budget-test",
            "attempt": 1,
            "stepId": "CalculateBudget",
            "workflowVersion": "python-v2",
            "schemaVersion": 1,
            "deadlineEpochMs": 1,
            "plan": case["plan"],
            "state": case["state"],
        }
    )


def test_estimate_and_two_independent_changes():
    req = snapshot()
    original = req.model_dump()
    expected = budget_sample()["expected"]
    quote = estimate(req)
    assert quote.totalCents == expected["original"]["totalCents"]
    assert quote.overBudgetCents == 11000
    assert not quote.hotelAdjusted and not quote.missing and not quote.suggestion
    assert quote.stays == [["201", "202"]]
    assert {item.category: item.amountCents for item in quote.breakdown} == {
        "门票费用": 24000,
        "住宿费用": 30000,
        "交通费用": 9000,
        "餐饮费用": 48000,
    }
    offers = options(req)
    assert [o.direction for o in offers] == ["lodging", "tickets"]
    for offer in offers:
        revised = apply_change(req, offer)
        case = expected[offer.direction]
        assert estimate(revised).totalCents == case["totalCents"]
        assert revised.state.routes == [[case["firstStop"]], ["102"]]
        assert revised.state.stays[0][0] == case["hotel"]
        if offer.direction == "tickets":
            assert schedule([revised.state.attractions[2]], req.plan.constraints) == [600]
        revised.state.attractions.clear()
        revised.state.stays.clear()
        assert req.model_dump() == original


@pytest.mark.parametrize("limit,over", [(111000, 0), (110999, 1), (0, 111000)])
def test_compare_integer_cents(limit, over):
    req = snapshot()
    req.plan.budgetCents = limit
    assert estimate(req).overBudgetCents == over
    assert bool(options(req)) == bool(over)


def test_unavailable_or_locked_items_cannot_turn_into_savings():
    req = snapshot()
    hotel, ticket = options(req)
    assert not options(req, frozenset({"101"}), frozenset({1}))
    with pytest.raises(ValueError):
        apply_change(req, ticket, frozenset({"101"}))
    with pytest.raises(ValueError):
        apply_change(req, hotel.model_copy(update={"savingsCents": 1}))
    req.state.attractions[2].priceCents = 0
    assert options(req)[1].savingsCents == 20000
    assert options(req)[1].before == "101"  # 102 is mandatory
    req.plan.constraints.avoid = ["河畔展馆"]
    assert options(req) == [hotel]
    req.plan.constraints.avoid = []
    req.state.attractions[2].openTime = "09:00-09:10"
    assert options(req) == [hotel]
    req.state.attractions[2].openTime = "全天"
    req.state.attractions[2].priceCents = None
    assert options(req) == [hotel]
    req.state.hotels[1].priceCents = None
    assert not options(req)
    with pytest.raises(ValueError):
        apply_change(req, hotel)


def test_missing_cost_is_not_a_free_item_or_a_discount():
    req = snapshot()
    req.state.hotels[0].priceCents = None
    req.state.attractions[1].priceCents = None
    req.plan.budgetCents = 0
    assert estimate(req).missing == ["第1天门票 江南展馆", "第1晚房价"]
    assert not options(req)
    req.state.attractions[1].priceCents = 0
    req.state.hotels[0].priceCents = 0
    assert estimate(req).missing == []


def test_second_change_uses_the_new_base():
    req = snapshot()
    req.plan.budgetCents = 80000
    hotel, ticket = options(req)
    one = apply_change(req, hotel)
    assert options(one) == [ticket]
    with pytest.raises(ValueError):
        apply_change(one, hotel)
    two = apply_change(one, ticket)
    assert estimate(two).overBudgetCents == 5000
    assert not options(two)
