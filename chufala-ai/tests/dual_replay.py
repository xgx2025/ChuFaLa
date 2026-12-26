"""Two independent loopback workers and optional real Java clients. Synthetic models only."""

import argparse
import asyncio
import json
import math
import multiprocessing
import os
import shutil
import socket
import subprocess
import time
from contextlib import ExitStack, contextmanager

import httpx
import uvicorn
from fixtures import ROOT
from test_chat import AUTH, BASE, execution, request
from test_workflow import PATH, STOP, payload


def serve(listener: socket.socket):
    os.environ["CHUFALA_TEST_REQUIRE_OWNER"] = "1"
    from replay import app

    server = uvicorn.Server(uvicorn.Config(app, access_log=False, log_level="warning"))
    asyncio.run(server.serve(sockets=[listener]))


@contextmanager
def worker(port=0):
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", port))
        url = f"http://127.0.0.1:{listener.getsockname()[1]}"
        proc = multiprocessing.get_context("spawn").Process(target=serve, args=(listener,))
        proc.start()
        try:
            with httpx.Client(base_url=url, trust_env=False) as client:
                for _ in range(250):
                    if not proc.is_alive():
                        raise RuntimeError("worker failed")
                    try:
                        response = client.get("/internal/v1/capabilities", headers=AUTH)
                        response.raise_for_status()
                        boot = response.json()["boot"]
                        break
                    except httpx.ConnectError:
                        time.sleep(0.05)
                else:
                    raise TimeoutError
            yield url, {**AUTH, "X-AI-Owner": boot}
        finally:
            proc.terminate()
            proc.join(5)


async def exercise(a, b, count, benchmark=False):
    async with httpx.AsyncClient(trust_env=False, timeout=8) as client:

        async def chat(i, owner, other=None):
            key = execution()
            key["messageId"] = str(9007199254740993 + i)
            body = request(
                **key,
                question="owner-probe",
                tools=[{"name": "lookup", "description": "test", "parameters": {}}],
            )
            async with client.stream(
                "POST", owner[0] + BASE + "stream", headers=owner[1], json=body
            ) as response:
                response.raise_for_status()
                lines = response.aiter_lines()
                first = json.loads(await anext(lines))
                assert first["type"] == "toolCall"
                result = {**key, "toolCallId": first["payload"]["toolCallId"], "result": "{}"}
                if other:
                    for path, data in (("result", result), ("stop", key)):
                        wrong = await client.post(
                            other[0] + BASE + path, headers=owner[1], json=data
                        )
                        assert wrong.status_code == 409 and wrong.json()["error"] == "wrong_owner"
                started = time.perf_counter()
                elapsed = None
                if i % 2:
                    stop = await client.post(owner[0] + BASE + "stop", headers=owner[1], json=key)
                    assert stop.json()["delivery"] == "signalled"
                else:
                    assert (
                        await client.post(owner[0] + BASE + "result", headers=owner[1], json=result)
                    ).status_code == 200
                    elapsed = 1000 * (time.perf_counter() - started)
                    assert [json.loads(line)["type"] async for line in lines] == [
                        "delta",
                        "complete",
                    ]
                if other:
                    assert (
                        await client.post(owner[0] + BASE + "result", headers=owner[1], json=result)
                    ).status_code == 409
                return elapsed

        for i in range(0, count, 10):
            await asyncio.gather(*(chat(j, a, b) for j in range(i, min(i + 10, count))))
        for repeat in range(20):
            data = payload()
            data["taskId"] = f"race-{repeat}"
            data["plan"]["budgetCents"] = 200100
            key = {"taskId": data["taskId"], "attempt": 1}
            assert (await client.post(a[0] + PATH, headers=AUTH, json=data)).status_code == 409
            run = asyncio.create_task(client.post(a[0] + PATH, headers=a[1], json=data))
            assert (await client.get(a[0] + "/test/started")).status_code == 200
            assert (await client.post(a[0] + PATH, headers=a[1], json=data)).json()[
                "error"
            ] == "in_flight"
            for path, obj in ((PATH, data), (STOP, key)):
                wrong = await client.post(b[0] + path, headers=a[1], json=obj)
                assert wrong.status_code == 409 and wrong.json()["error"] == "wrong_owner"
            assert (await client.post(a[0] + STOP, headers=a[1], json=key)).json()[
                "delivery"
            ] == "signalled"
            assert (await run).status_code == 409
            assert (await client.post(a[0] + PATH, headers=a[1], json=data)).json()[
                "error"
            ] == "stopped"

        async def measure(workers, concurrency):
            gate = asyncio.Semaphore(concurrency)
            queue = []
            hits = [0] * len(workers)
            start = time.perf_counter()

            async def mixed(i):
                async with gate:
                    queue.append(1000 * (time.perf_counter() - start))
                    slot = (i // 2) % len(workers)
                    hits[slot] += 1
                    return await chat(count + i, workers[slot])

            durations = await asyncio.gather(*(mixed(i) for i in range(count)))
            results = sorted(t for t in durations if t is not None)
            assert len(results) == count // 2
            print(
                json.dumps(
                    {
                        "workers": len(workers),
                        "concurrency": concurrency,
                        "hits": hits,
                        "requestsPerSecond": round(count / (time.perf_counter() - start), 1),
                        "clientQueueP95Ms": round(queue[math.ceil(0.95 * count) - 1], 1),
                        "resultP95Ms": round(results[math.ceil(0.95 * len(results)) - 1], 1),
                    }
                )
            )

        if benchmark:
            for workers in [(a,), (a, b)]:
                for concurrency in (1, 5, 10):
                    await measure(workers, concurrency)


def main(java: bool, benchmark: bool):
    with ExitStack() as stack:
        a = stack.enter_context(worker())
        b = stack.enter_context(worker())
        assert a[1] != b[1]
        asyncio.run(exercise(a, b, 40, benchmark))
        if java:
            mvn = shutil.which("mvn")
            if not mvn or not all(
                os.getenv(f"CHUFALA_TEST_{key}_PORT") for key in ("MYSQL", "REDIS")
            ):
                raise RuntimeError("Maven and isolated MySQL/Redis required")
            subprocess.run(
                [
                    mvn,
                    "-B",
                    "--no-transfer-progress",
                    "-Dtest=WorkflowReplayIT#normal+stopDuringModel,ChatReplayIT#sourcesAndLiveLookupsAreSeparate+providerFailureAfterToolCannotReplayTheQuote",
                    "-Dsurefire.failIfNoSpecifiedTests=false",
                    "test",
                ],
                cwd=ROOT.parent / "chufala-backend",
                check=True,
                env={
                    **os.environ,
                    "CHUFALA_TEST_AI_PORT": a[0].rsplit(":", 1)[1],
                    "CHUFALA_TEST_POOL": f"a={a[0]},b={b[0]}",
                },
            )
    with (
        worker(int(a[0].rsplit(":", 1)[1])) as replacement,
        httpx.Client(trust_env=False) as client,
    ):
        old = client.post(replacement[0] + BASE + "stop", headers=a[1], json=execution())
        assert old.status_code == 409 and old.json()["error"] == "wrong_owner"
    print("D1/D2 passed: 20 deliveries, 20 cancellations, 20 plan races, wrong owner, restart")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--java", action="store_true")
    parser.add_argument("--benchmark", action="store_true")
    args = parser.parse_args()
    main(args.java, args.benchmark)
