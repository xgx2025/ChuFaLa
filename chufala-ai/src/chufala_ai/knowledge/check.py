"""Read-only check for the configured travel guide collection. No catalog or model required."""

import asyncio
import os

import httpx

from chufala_ai.knowledge.guide import COLLECTION, Guide


async def exists(guide: Guide, http: httpx.AsyncClient) -> bool:
    result = (await guide.post(http, "collections/has"))["data"]["has"]
    if type(result) is not bool:
        raise ValueError("unexpected collection status")
    return result


async def main() -> None:
    url = os.getenv("AI_KNOWLEDGE_URL", "").strip().rstrip("/")
    if not url:
        raise SystemExit("AI_KNOWLEDGE_URL is required")
    guide = Guide(url, {}, os.getenv("AI_KNOWLEDGE_TOKEN", "").strip())
    try:
        async with httpx.AsyncClient(trust_env=False, timeout=5) as http:
            found = await exists(guide, http)
    except httpx.HTTPStatusError as exc:
        raise SystemExit(f"Milvus HTTP {exc.response.status_code}") from None
    except (httpx.HTTPError, httpx.InvalidURL, ValueError, KeyError, TypeError) as exc:
        raise SystemExit(f"Milvus check failed ({type(exc).__name__})") from None
    if not found:
        raise SystemExit(f"{COLLECTION} missing")
    print(f"{COLLECTION} exists")


if __name__ == "__main__":
    asyncio.run(main())
