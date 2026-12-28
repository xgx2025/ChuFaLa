"""Reviewed, static travel notes. No model, user document or experimental index."""

import asyncio
import logging
import re
from dataclasses import dataclass, field
from datetime import date, datetime, timedelta, timezone
from pathlib import Path
from typing import Any, Literal
from zlib import crc32

import httpx
from pydantic import BaseModel, ConfigDict, Field, TypeAdapter, model_validator

COLLECTION = "chufala_travel_guide_v1"
DIMENSION = 512
MISSING = "没有找到可靠且在有效期内的资料。请核对城市和景点全名，或向景区确认。"
TOPICS = {
    "历史沿革": ("历史沿革", "历史", "来历", "由来"),
    "建筑特色": ("建筑有什么特色", "建筑特色", "建筑风格"),
    "参观礼仪": ("参观礼仪", "参观须知"),
    "无障碍设施": ("无障碍设施", "无障碍通道"),
}
LIVE = re.compile(
    "天气|气温|降雨|下雨|预报|气象|温度|价格|票价|房价|门票|收费|免费|费用|"
    "多少钱|几元|报价|优惠|折扣|订单|下单|预订|预定|支付|退款|库存|余票|空房|"
    "余房|剩余|有房|几间|几块|元一|元每|元起|预售|开放时间|营业|闭馆|实时|今日|今天|明天|现在|weather|price|stock|order",
    re.IGNORECASE,
)
LABEL = r"^[一-鿿A-Za-z0-9·]{2,40}$"
logger = logging.getLogger("uvicorn.error.knowledge")


class Note(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True, strict=True)
    id: int = Field(gt=0, le=2**31 - 1)
    source: str = Field(pattern=r"^[一-鿿A-Za-z0-9·《》第期版页年月日（）-]{2,80}$")
    city: str = Field(pattern=LABEL)
    attraction: str = Field(pattern=LABEL)
    topic: Literal["历史沿革", "建筑特色", "参观礼仪", "无障碍设施"]
    updated: date
    validFrom: date
    validUntil: date
    text: str = Field(pattern=r"^[一-鿿A-Za-z0-9，。！？、：；“”《》（）·-]{4,400}$")

    @model_validator(mode="after")
    def check(self):
        if self.validFrom > self.validUntil or self.updated > self.validUntil:
            raise ValueError("invalid dates")
        if LIVE.search(self.text) or re.search(
            r"[0-9零一二三四五六七八九十百千万两]+元", self.text
        ):
            raise ValueError("static notes only")
        return self

    def citation(self) -> str:
        return (
            f"{self.text}\n\n资料来源　{self.source}（编号 {self.id}）  \n"
            f"{self.city} · {self.attraction} · {self.topic}　更新于 {self.updated}  \n"
            f"有效期　{self.validFrom} 至 {self.validUntil}"
        )


def vector(text: str) -> list[float]:
    """Local character bigram counts, cosine retrieval. Never send raw questions."""
    out = [0.0] * DIMENSION
    for i in range(len(text) - 1):
        out[crc32(text[i : i + 2].encode()) % DIMENSION] += 1
    return out


def read_notes(path: str) -> dict[int, Note]:
    notes = TypeAdapter(list[Note]).validate_json(Path(path).read_bytes())
    catalog = {n.id: n for n in notes}
    if not catalog or len(catalog) != len(notes):
        raise ValueError("empty catalog or duplicate id")
    return catalog


@dataclass(frozen=True)
class Guide:
    url: str
    notes: dict[int, Note]
    token: str = field(default="", repr=False)

    @classmethod
    def load(cls, url: str, path: str, token: str) -> "Guide":
        if not url:
            return cls("", {})
        try:
            return cls(url.rstrip("/"), read_notes(path), token)
        except (OSError, ValueError):
            logger.warning("knowledge catalog unavailable")
            return cls(url, {})

    async def post(self, http: httpx.AsyncClient, action: str, **params: Any) -> dict[str, Any]:
        response = await http.post(
            f"{self.url}/v2/vectordb/{action}",
            json={"collectionName": COLLECTION, **params},
            headers={"Authorization": f"Bearer {self.token}"} if self.token else {},
        )
        response.raise_for_status()
        data = response.json()
        if data["code"] != 0:
            raise ValueError("index unavailable")
        return data

    def rerank(self, hits: list[dict[str, Any]], question: str, topic: str, day: date) -> str:
        candidates: list[Note] = []
        for hit in hits:
            # Only quote exact editions present in the reviewed local catalog.
            note = self.notes.get(hit["id"])
            if (
                note
                and note.model_dump(mode="json", exclude={"id"}) == hit["note"]
                and note.validFrom <= day <= note.validUntil
                and note.updated <= day
                and note.topic == topic
                and question == note.city + note.attraction
            ):
                candidates.append(note)
        if not candidates:
            return MISSING
        candidates.sort(key=lambda n: (n.updated, -n.id), reverse=True)
        best = candidates[0]
        # A partial index must not silently turn an old or disputed edition into a fact.
        if any(
            n.city + n.attraction == question
            and n.topic == topic
            and n.validFrom <= day <= n.validUntil
            and n.updated <= day
            and (
                n.updated > best.updated
                or (n.updated == best.updated and n.text != best.text)
                or (n.city, n.attraction) != (best.city, best.attraction)
            )
            for n in self.notes.values()
        ):
            return MISSING
        return best.citation()

    async def answer(
        self,
        http: httpx.AsyncClient,
        question: str,
        day: date | None = None,
        *,
        trace: dict[str, Any] | None = None,
    ) -> str | None:
        info = trace if trace is not None else {}
        query = self.prepare(question, info)
        if isinstance(query, tuple):
            return await self.search(http, query, info, day)
        return query

    def prepare(self, question: str, info: dict[str, Any]) -> tuple[str, str] | str | None:
        """Only a validated place and topic may start a search."""
        info.update(reason="bypass", searched=False)
        q = re.sub(r"[\s，,、。？！!?：:]", "", question)
        if LIVE.search(q):
            info["reason"] = "live"
            return None
        q = re.sub(r"(?:是什么|是怎样的|有哪些|怎么样|呢|吗)$", "", q)
        topic = next((k for k, names in TOPICS.items() if q.endswith(names)), None)
        explicit = q.startswith("查资料")
        if not topic or (not self.url and not explicit):
            info["reason"] = "topic" if not topic else "disabled"
            return MISSING if explicit else None
        suffix = next(name for name in TOPICS[topic] if q.endswith(name))
        place = re.sub(r"^(?:查资料)?(?:请问|请?介绍(?:一下)?|(?:你能|请)?讲讲)?", "", q)
        place = place.removesuffix(suffix).removesuffix("有哪些").removesuffix("的")
        if not self.url or not self.notes:
            info["reason"] = "catalog" if self.url else "disabled"
            return MISSING
        # Exclude personal details, multi-place questions and ambiguous short names.
        places = {
            (n.city, n.attraction)
            for n in self.notes.values()
            if place in (n.city + n.attraction, n.city + "的" + n.attraction)
        }
        if len(places) != 1:
            info["reason"] = "ambiguous"
            return MISSING
        city, attraction = places.pop()
        return city + attraction, topic

    async def search(
        self,
        http: httpx.AsyncClient,
        query: tuple[str, str],
        info: dict[str, Any],
        day: date | None = None,
    ) -> str:
        place, topic = query
        try:
            async with asyncio.timeout(1.5):
                info["searched"] = True
                result = await self.post(
                    http,
                    "entities/search",
                    data=[vector(place + topic)],
                    limit=20,
                    outputFields=["id", "note"],
                    consistencyLevel="Strong",
                )
                today = day or datetime.now(timezone(timedelta(hours=8))).date()
                hits = result["data"]
                if not isinstance(hits, list):
                    raise TypeError("invalid hits")
                answer = self.rerank(hits, place, topic, today)
                info.update(candidates=len(hits), reason="hit" if answer != MISSING else "rejected")
                if answer != MISSING:
                    info["noteId"] = next(
                        n.id for n in self.notes.values() if n.citation() == answer
                    )
                return answer
        except (TimeoutError, httpx.TimeoutException):
            info["reason"] = "timeout"
            return MISSING
        except (ValueError, KeyError, TypeError, httpx.HTTPError, httpx.InvalidURL):
            info["reason"] = "index"
            logger.warning("knowledge lookup unavailable")
            return MISSING
