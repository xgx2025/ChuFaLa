"""Read Jackson output after BudgetContractTest. Missing/stale fixtures must fail CI."""

import json

from test_budget_protocol import M0, SAMPLES, parse

from chufala_ai.api.budget_protocol import (
    Interrupted,
    OperationResult,
    ResumeRequest,
    StartRequest,
    StepRequest,
)
from chufala_ai.budget.identity import digest, evidence, input_digest, marker

if __name__ == "__main__":
    path = M0.parents[3] / "target/budget-contract/java.json"
    messages = json.loads(path.read_text(encoding="utf-8"))
    assert messages.keys() == SAMPLES.keys(), "run BudgetContractTest on this checkout"
    for name, body in messages.items():
        value = parse(name, body)
        assert value == parse(name, SAMPLES[name]["body"]), name
        if isinstance(value, StepRequest | StartRequest | ResumeRequest):
            assert input_digest(value) == value.operation.inputDigest, name
        if isinstance(value, OperationResult) and isinstance(value.outcome, Interrupted):
            request = {"interrupt": "start", "reissued": "refresh", "priceWait": "reprice"}[name]
            parent = parse(request, messages[request])
            snapshot = (
                parent.snapshot if isinstance(parent, StartRequest) else parent.command.snapshot
            )
            assert value.operation == parent.operation and value.graph == parent.graph
            assert value.outcome.draft.draftDigest == evidence(snapshot)
            for option in value.outcome.options:
                item = option.change.model_dump() if option.change else None
                assert option.previewDigest == digest([marker(parent), evidence(snapshot), item])
    print(f"Java to Pydantic: {len(messages)} matching messages")
