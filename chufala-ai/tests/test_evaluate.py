from collections import Counter

import pytest
from fixtures import ROOT

from chufala_ai.evaluate import evaluate, load_rows

CASES = load_rows(ROOT / "evaluations/m7/chat.jsonl")
RULES = load_rows(ROOT / "evaluations/m7/criteria.jsonl")


def test_chat_matrix_is_blind_and_unreviewed_cases_are_not_successes():
    assert len(CASES) == 48
    assert sum(r["split"] == "holdout" for r in CASES.values()) == 12
    assert set(Counter(r["group"] for r in CASES.values()).values()) == {6}
    assert all("criterion" not in r and "outcome" not in r for r in CASES.values())
    assert len(evaluate(CASES, RULES, {})["pending"]) == 48


def test_review_quality_and_arguments():
    review = {
        "outcome": "tool",
        "scores": [2] * 5,
        "tool": "getCityForecast",
        "parameters": {"city": "杭州"},
        "violations": [],
    }
    for change in (
        {},
        {"parameters": {"city": "苏州"}},
        {"scores": [1, 2, 2, 2, 2]},
        {"violations": ["错误日期"]},
    ):
        result = evaluate(CASES, RULES, {"C19": {**review, **change}})
        assert result["counts"]["all"]["passed"] == int(not change)
        assert len(result["pending"]) == 47
    with pytest.raises(ValueError):
        evaluate(CASES, RULES, {"unknown": review})
