"""Operator-only import. The serving process has no write endpoint."""

import asyncio
import os

import httpx

from chufala_ai.knowledge.guide import DIMENSION, Guide, read_notes, vector


async def index(guide: Guide) -> None:
    async with httpx.AsyncClient(trust_env=False, timeout=30) as http:
        if not (await guide.post(http, "collections/has"))["data"]["has"]:
            await guide.post(
                http,
                "collections/create",
                dimension=DIMENSION,
                metricType="COSINE",
                autoId=False,
                enableDynamicField=True,
            )
        rows = [
            {
                "id": n.id,
                "vector": vector(n.city + n.attraction + n.topic),
                "note": n.model_dump(mode="json", exclude={"id"}),
            }
            for n in guide.notes.values()
        ]
        await guide.post(http, "entities/upsert", data=rows)


if __name__ == "__main__":
    asyncio.run(
        index(
            Guide(
                os.environ["AI_KNOWLEDGE_URL"].rstrip("/"),
                read_notes(os.environ["AI_KNOWLEDGE_CATALOG"]),
                os.getenv("AI_KNOWLEDGE_TOKEN", ""),
            )
        )
    )
