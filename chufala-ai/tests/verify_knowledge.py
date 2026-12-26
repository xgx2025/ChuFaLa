"""Read-only acceptance against the configured Milvus. No upstream models or mutations."""

import asyncio
import json
import math
import time
from collections import Counter
from dataclasses import replace
from datetime import datetime, timedelta, timezone
from pathlib import Path

import httpx
from fixtures import SETTINGS

from chufala_ai.core.settings import Settings
from chufala_ai.knowledge.guide import COLLECTION, MISSING, TOPICS, Guide, Note, read_notes


class SearchOnly(httpx.AsyncHTTPTransport):
    """Allow only the serving client's retrieval request, including during Java replay."""

    def __init__(self, url: str):
        super().__init__(trust_env=False)
        self.endpoint = httpx.URL(url.rstrip("/") + "/v2/vectordb/entities/search")
        self.ids: list[int] = []

    async def handle_async_request(self, request: httpx.Request) -> httpx.Response:
        if request.method != "POST" or request.url != self.endpoint:
            raise RuntimeError("Only the configured vector search endpoint is permitted")
        body = json.loads(request.content)
        if (
            body.get("collectionName") != COLLECTION
            or set(body) != {"collectionName", "data", "limit", "outputFields", "consistencyLevel"}
            or body["limit"] != 20
            or body["consistencyLevel"] != "Strong"
        ):
            raise RuntimeError("Unexpected search scope")
        reply = await super().handle_async_request(request)
        await reply.aread()
        self.ids = [r["id"] for r in reply.json()["data"]]
        return reply


def configuration() -> Settings:
    local = Settings.from_env()
    if not local.knowledge_url or not local.knowledge_catalog:
        raise ValueError("Set AI_KNOWLEDGE_URL and AI_KNOWLEDGE_CATALOG")
    return replace(
        SETTINGS,
        model_key="",
        doubao_key="",
        knowledge_url=local.knowledge_url,
        knowledge_catalog=local.knowledge_catalog,
        knowledge_token=local.knowledge_token,
    )


def active(notes: dict[int, Note]) -> list[Note]:
    day = datetime.now(timezone(timedelta(hours=8))).date()
    result: dict[tuple[str, str, str], Note] = {}
    for note in sorted(notes.values(), key=lambda n: (n.updated, -n.id), reverse=True):
        if note.validFrom <= day <= note.validUntil and note.updated <= day:
            key = (note.city, note.attraction, note.topic)
            best = result.setdefault(key, note)
            if best.updated == note.updated and best.text != note.text:
                raise ValueError(f"Conflicting editions: {note.id}, {best.id}")
    if not result:
        raise ValueError("No current editions")
    return sorted(result.values(), key=lambda n: n.id)


def write_cases(settings: Settings, path: Path) -> None:
    current = active(read_notes(settings.knowledge_catalog))
    cases = [
        {"id": n.id, "question": f"查资料 {n.city}{n.attraction}{n.topic}", "answer": n.citation()}
        for n in current
    ]
    cases.append({"id": 0, "question": "查资料 未提供景点名称的历史", "answer": MISSING})
    path.write_text(json.dumps(cases, ensure_ascii=False), encoding="utf-8")


async def verify() -> None:
    settings = configuration()
    notes = read_notes(settings.knowledge_catalog)
    guide = Guide(settings.knowledge_url.rstrip("/"), notes, settings.knowledge_token)
    current = active(notes)
    transport = SearchOnly(guide.url)
    elapsed = []
    ranks: Counter[int] = Counter()
    failures = []
    async with httpx.AsyncClient(transport=transport, trust_env=False) as http:
        for note in current:
            place = note.city + note.attraction
            synonym = TOPICS[note.topic][-1]
            for question in (f"查资料 {place}{note.topic}", f"请介绍一下{place}的{synonym}？"):
                transport.ids.clear()
                trace = {}
                start = time.perf_counter()
                answer = await guide.answer(http, question, trace=trace)
                elapsed.append((time.perf_counter() - start) * 1000)
                if (
                    answer != note.citation()
                    or trace.get("noteId") != note.id
                    or note.id not in transport.ids
                    or len(transport.ids) > 20
                ):
                    failures.append((note.id, trace.get("reason")))
                else:
                    ranks[transport.ids.index(note.id) + 1] += 1
        sample = current[0]
        place = sample.city + sample.attraction
        topic = sample.topic
        for suffix in ("天气", "票价", "实时库存", "订单", "开放时间"):
            trace = {}
            result = await guide.answer(http, place + topic + "和" + suffix, trace=trace)
            if result is not None or trace["searched"] or trace["reason"] != "live":
                raise RuntimeError("Real-time query reached static knowledge")
        for question in (
            "查资料 未匹配的城市" + sample.attraction + topic,
            "查资料 " + sample.attraction + topic,
            "账号123" + place + topic,
        ):
            trace = {}
            if await guide.answer(http, question, trace=trace) != MISSING or trace["searched"]:
                raise RuntimeError("Unexpected retrieval for ambiguous or private query")
        day = max(n.validUntil for n in notes.values())
        # Withdraw a topic in memory only. The unchanged remote hit must be rejected.
        removed = replace(
            guide,
            notes={
                k: v
                for k, v in notes.items()
                if (v.city, v.attraction, v.topic) != (sample.city, sample.attraction, topic)
            },
        )
        if any(n.city + n.attraction == place and n.topic != topic for n in removed.notes.values()):
            trace = {}
            transport.ids.clear()
            answer = await removed.answer(http, place + topic, trace=trace)
            if (
                answer != MISSING
                or trace.get("reason") != "rejected"
                or sample.id not in transport.ids
            ):
                raise RuntimeError("Withdrawn edition was not rejected")
            withdrawn = True
        else:
            withdrawn = False
        if day.year < 9999:
            trace = {}
            answer = await guide.answer(http, place + topic, day + timedelta(days=1), trace=trace)
            if answer != MISSING or trace.get("reason") != "rejected":
                raise RuntimeError("Expired edition was not rejected after retrieval")
    elapsed.sort()
    print(
        json.dumps(
            {
                "active": len(current),
                "questions": len(elapsed),
                "citationRanks": ranks,
                "failureIdsAndReasons": failures,
                "liveBypasses": 5,
                "missingOrPrivate": 3,
                "expiredChecked": day.year < 9999,
                "withdrawnChecked": withdrawn,
                "p50Ms": round(elapsed[math.ceil(len(elapsed) * 0.5) - 1], 1),
                "p95Ms": round(elapsed[math.ceil(len(elapsed) * 0.95) - 1], 1),
            }
        )
    )
    if failures:
        raise SystemExit(1)


if __name__ == "__main__":
    asyncio.run(verify())
