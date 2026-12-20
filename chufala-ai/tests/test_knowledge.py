"""Frozen questions run before chat and optionally against a disposable local Milvus."""

import asyncio
import json
import os
from datetime import date

import httpx
import pytest
from fixtures import ROOT

from chufala_ai.knowledge.guide import COLLECTION, MISSING, Guide, Note

CATALOG = str(ROOT / "evaluations/v1/knowledge.json")
DAY = date(2026, 12, 20)
GUIDE = Guide.load("http://index.invalid", CATALOG, "")
QUESTION = "请介绍杭州云舟馆的建筑特色？"


def hits():
    return [
        {"id": i, "note": n.model_dump(mode="json", exclude={"id"})} for i, n in GUIDE.notes.items()
    ]


def search(request: httpx.Request):
    payload = json.loads(request.content)
    assert payload["collectionName"] == COLLECTION != "test_vector_store"
    assert request.url.path == "/v2/vectordb/entities/search"
    assert set(payload) == {"collectionName", "data", "limit", "outputFields", "consistencyLevel"}
    assert all(isinstance(n, float) for n in payload["data"][0])
    return httpx.Response(200, json={"code": 0, "data": hits()})


async def fixed(guide: Guide, http: httpx.AsyncClient):
    assert await guide.answer(http, QUESTION, DAY) == (
        "展厅以船形木梁连接两座内院。\n\n资料来源　合成展馆导览第六页（编号 6）  \n"
        "杭州 · 云舟馆 · 建筑特色　更新于 2026-01-01  \n有效期　2026-01-01 至 2035-12-31"
    )
    for q, expected in (
        ("苏州云舟馆的建筑风格是什么？", "入口设有月洞门"),
        ("查资料 杭州 云舟馆 由来", "旧址为织造工坊"),
        ("杭州云舟馆参观须知", MISSING),
        ("杭州石砚园参观礼仪", MISSING),
        ("云舟馆历史", MISSING),
        ("广州云舟馆建筑特色", MISSING),
        ("查资料 杭州云舟馆 考古", MISSING),
    ):
        assert expected in (await guide.answer(http, q, DAY) or "")


def test_fixed_questions():
    async def run():
        async with httpx.AsyncClient(transport=httpx.MockTransport(search)) as http:
            await fixed(GUIDE, http)
        if port := os.getenv("CHUFALA_TEST_MILVUS_PORT"):
            async with httpx.AsyncClient(trust_env=False) as http:
                await fixed(Guide(f"http://127.0.0.1:{int(port)}", GUIDE.notes), http)

    asyncio.run(run())


def test_stale_unreviewed_or_conflicting_hits():
    place = "杭州云舟馆"
    rows = hits()
    assert GUIDE.rerank(rows[:1], place, "建筑特色", DAY) == MISSING
    assert GUIDE.rerank(rows[:1], place, "建筑特色", date(2026, 1, 1)) == MISSING
    assert GUIDE.rerank(rows[5:6], place, "建筑特色", date(2026, 1, 2)) == MISSING
    assert GUIDE.rerank(rows[3:5], place, "建筑特色", DAY) == MISSING
    assert GUIDE.rerank(rows, place, "建筑特色", date(2036, 1, 1)) == MISSING
    assert GUIDE.rerank(rows, place, "建筑特色", date(2026, 1, 1)) == MISSING
    assert GUIDE.rerank(rows, place, "建筑特色", date(2026, 1, 2)) == MISSING
    rows[5]["note"]["text"] = "伪造资料。"
    assert GUIDE.rerank(rows[5:], place, "建筑特色", DAY) == MISSING
    assert GUIDE.rerank([], place, "建筑特色", DAY) == MISSING


def test_no_private_or_live_lookup():
    def forbidden(request: httpx.Request):
        pytest.fail("unexpected search")

    async def run():
        async with httpx.AsyncClient(transport=httpx.MockTransport(forbidden)) as http:
            for q in ("天气", "房价", "还有空房吗", "订单", "库存", "还有余票吗", "票价", "预订"):
                assert await GUIDE.answer(http, q + "，杭州云舟馆的历史", DAY) is None
            assert await GUIDE.answer(http, "你好", DAY) is None
            assert await GUIDE.answer(http, "账号123杭州云舟馆历史", DAY) == MISSING
            assert await Guide("", {}).answer(http, QUESTION, DAY) is None
            assert (
                await Guide.load("bad", "missing.json", "").answer(http, QUESTION, DAY) == MISSING
            )

    asyncio.run(run())


@pytest.mark.parametrize("value", [None, {"code": 1}, {"code": 0, "data": [{}]}, "slow"])
def test_faults(value):
    async def broken(request: httpx.Request):
        if value == "slow":
            await asyncio.sleep(10)
        if value is None:
            raise httpx.ConnectError("test")
        return httpx.Response(200, json=value)

    async def run():
        async with httpx.AsyncClient(transport=httpx.MockTransport(broken)) as http:
            assert await GUIDE.answer(http, QUESTION, DAY) == MISSING

    asyncio.run(run())


@pytest.mark.parametrize(
    "change",
    [
        {"source": ""},
        {"source": "https://fake"},
        {"updated": "2036-01-01"},
        {"text": "门票价格为零。"},
        {"text": "每位十元。"},
        {"text": "<script>"},
        {"owner": "1"},
    ],
)
def test_import_rejects_unsafe_fields(change):
    with pytest.raises(ValueError):
        Note.model_validate_json(json.dumps({**hits()[0]["note"], "id": 1, **change}))
