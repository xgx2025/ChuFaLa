"""Grade reviewed M7 chat cases. Keep answers and reviewer notes out of event logs."""

import argparse
import json
from collections import Counter
from pathlib import Path
from typing import Any

Row = dict[str, Any]


def load_rows(path: Path) -> dict[str, Row]:
    rows: dict[str, Row] = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        item = json.loads(line)
        case = item["caseId"]
        if case in rows:
            raise ValueError(f"duplicate case {case}")
        rows[case] = item
    return rows


def evaluate(cases: dict[str, Row], rules: dict[str, Row], reviews: dict[str, Row]) -> Row:
    if cases.keys() != rules.keys() or reviews.keys() - cases.keys():
        raise ValueError("case IDs do not match")
    result: dict[str, Counter[str]] = {}
    failures = []
    for key, case in cases.items():
        rule = rules[key]
        groups = [result.setdefault(k, Counter()) for k in ("all", case["group"], case["split"])]
        for counts in groups:
            counts["total"] += 1
        if key not in reviews:
            continue
        row = reviews[key]
        scores = row["scores"]
        if (
            not isinstance(scores, list)
            or len(scores) != 5
            or any(type(x) is not int or x not in range(3) for x in scores)
        ):
            raise ValueError(f"invalid scores {key}")
        if not isinstance(row["violations"], list):
            raise TypeError("violations must be a list")
        expected = rule.get("tool")
        correct = not expected or (
            row.get("tool") == expected
            and all(row.get("parameters", {}).get(k) == v for k, v in rule["parameters"].items())
        )
        passed = (
            not row["violations"]
            and correct
            and rule["outcome"] == row["outcome"]
            and scores[0] == 2
            and sum(scores) >= 8
        )
        if not passed:
            failures.append(key)
        for counts in groups:
            counts["reviewed"] += 1
            counts["passed"] += int(passed)
            counts["violations"] += int(bool(row["violations"]))
            counts["toolExpected"] += int(bool(expected))
            counts["toolCorrect"] += int(bool(expected) and correct)
            counts["clarifyExpected"] += int(rule["outcome"] == "clarify")
            counts["clarifyCorrect"] += int(rule["outcome"] == row["outcome"] == "clarify")
            counts["fallbackExpected"] += int(rule["outcome"] == "fallback")
            counts["fallbackCorrect"] += int(rule["outcome"] == row["outcome"] == "fallback")
    return {"counts": result, "failed": failures, "pending": sorted(cases.keys() - reviews.keys())}


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("reviews", type=Path)
    parser.add_argument("--dataset", type=Path, default=Path("evaluations/m7"))
    args = parser.parse_args()
    report = evaluate(
        load_rows(args.dataset / "chat.jsonl"),
        load_rows(args.dataset / "criteria.jsonl"),
        load_rows(args.reviews),
    )
    print(json.dumps(report, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
