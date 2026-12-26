"""Frozen routing and retrieval cases against simulated results or an isolated Milvus."""

import asyncio
import json
import os
from collections import Counter
from dataclasses import replace
from pathlib import Path

import httpx
from fixtures import ROOT
from test_knowledge import DAY, GUIDE

from chufala_ai.knowledge.guide import MISSING, Guide, Note

CASES = ROOT / "evaluations/m7/knowledge.jsonl"


def notes():
    items = dict(GUIDE.notes)
    for key, city, place, topic, text in [
        (8, "苏州", "云舟馆", "参观礼仪", "入馆后请保持安静。"),
        (9, "苏州", "云舟馆", "无障碍设施", "南门设置缓坡通道。"),
        (10, "杭州", "云图馆", "历史沿革", "旧址为码头。"),
        (11, "杭州", "云图馆", "历史沿革", "旧址为书院。"),
        *((k, "杭州", f"云舟分馆{k}", "建筑特色", "建筑材料为青砖。") for k in range(12, 36)),
    ]:
        template = items[6].model_dump(mode="json")
        template.update(id=key, city=city, attraction=place, topic=topic, text=text)
        items[key] = Note.model_validate_json(json.dumps(template))
    return items


async def evaluate(port: str | None):
    catalog = notes()
    guide = replace(GUIDE, notes=catalog)
    hits = [
        {"id": i, "note": n.model_dump(mode="json", exclude={"id"})} for i, n in catalog.items()
    ]
    if port:
        guide = Guide(f"http://127.0.0.1:{int(port)}", catalog)
    received: list[int] = []

    async def observe(response: httpx.Response):
        await response.aread()
        received[:] = [h["id"] for h in response.json()["data"]]

    mock = httpx.MockTransport(lambda _: httpx.Response(200, json={"code": 0, "data": hits}))
    results: Counter[str] = Counter()
    async with httpx.AsyncClient(
        transport=None if port else mock, trust_env=False, event_hooks={"response": [observe]}
    ) as client:
        for row in CASES.read_text("utf-8").splitlines():
            case = json.loads(row)
            trace = {}
            received.clear()
            answer = await guide.answer(client, case["question"], DAY, trace=trace)
            expected = case["expected"]
            if isinstance(expected, int):
                assert trace["searched"] and expected in received, case["caseId"]
                assert not port or len(received) <= 20
                assert trace["noteId"] == expected and answer == catalog[expected].citation()
                results["hit"] += 1
            elif expected == "live":
                assert not received and answer is None and trace["reason"] == "live"
                results["live"] += 1
            else:
                assert answer == MISSING and trace["reason"] not in {"timeout", "index", "catalog"}
                results["missing"] += 1
    assert results == {"hit": 16, "missing": 16, "live": 8}
    print("Milvus" if port else "mock", results)


def test_collection_check_is_read_only():
    from chufala_ai.knowledge.check import exists
    from chufala_ai.knowledge.guide import COLLECTION

    paths = []

    def handler(request):
        paths.append(request.url.path)
        assert json.loads(request.content) == {"collectionName": COLLECTION}
        return httpx.Response(200, json={"code": 0, "data": {"has": False}})

    async def check():
        async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as http:
            assert not await exists(GUIDE, http)

    asyncio.run(check())
    assert paths == ["/v2/vectordb/collections/has"]


def test_frozen_knowledge():
    asyncio.run(evaluate(None))
    if port := os.getenv("CHUFALA_TEST_M7_MILVUS_PORT"):
        asyncio.run(evaluate(port))


if __name__ == "__main__":
    # Write a synthetic catalog for the operator to import in an empty test instance.
    import sys

    Path(sys.argv[1]).write_text(
        json.dumps([n.model_dump(mode="json") for n in notes().values()], ensure_ascii=False),
        encoding="utf-8",
    )
