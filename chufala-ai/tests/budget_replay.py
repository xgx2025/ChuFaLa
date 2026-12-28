"""Explicit workflow replay with disposable local services and no live model."""

import argparse
import importlib
import os
import shutil
import subprocess
import tempfile
from pathlib import Path

import psycopg
from budget_http import Lab
from fixtures import ROOT


def workflow(browser=False, dual=False):
    if not __debug__ or getattr(os, "geteuid", lambda: 1)() == 0:
        raise RuntimeError("requires assertions and a non-root test account")
    tests = {}
    if browser:
        python = Path(os.environ["CHUFALA_TEST_BROWSER_PYTHON"]).resolve(strict=True)
        tests["CHUFALA_TEST_BROWSER_PYTHON"] = str(python)
    for key in ("MYSQL_PORT", "REDIS_PORT", "MYSQL_PASSWORD"):
        name = "CHUFALA_TEST_" + key
        tests[name] = os.environ[name]
        if key.endswith("_PORT") and not 0 < int(tests[name]) <= 65535:
            raise ValueError(name)
    for name in list(os.environ):
        if dual and name.upper() not in {
            "PATH", "HOME", "SYSTEMROOT", "USERPROFILE", "LOCALAPPDATA", "APPDATA", "TEMP",
            "TMP", "TMPDIR", "PROGRAMFILES", "PROGRAMFILES(X86)", "GUIDE_DIST", "JAVA_HOME",
            "MAVEN_HOME", "COMSPEC", "PATHEXT", "WINDIR", "PYTHONUTF8", "PYTHONIOENCODING",
            "LANG", "TZ", "LD_LIBRARY_PATH",
        }:
            del os.environ[name]
            continue
        if name.startswith(
            ("PG", "AI_", "CHUFALA_", "LANGSMITH", "LANGCHAIN", "DEEPSEEK", "DOUBAO", "OPENAI")
        ):
            del os.environ[name]
    os.environ["LC_ALL"] = "C"
    pgserver = importlib.import_module("pgserver")
    mvn = shutil.which("mvn")
    assert mvn
    with tempfile.TemporaryDirectory(prefix="p7-" if dual else "p5b-", dir=ROOT / ".venv") as folder:
        path = Path(folder)
        with pgserver.get_server(path / "pg") as server:
            dsn = server.get_uri()
            with psycopg.connect(dsn, autocommit=True) as db:
                lab = Lab(path, dsn, db)
                assert Path(lab.scalar("SHOW data_directory")).resolve() == (path / "pg").resolve()
                lab.init()
                if dual:
                    from budget_dual import run

                    run(lab, dict(os.environ, **tests))
                    return
                with lab.worker() as worker:
                    env = dict(os.environ, **tests)
                    env["CHUFALA_TEST_GRAPH_PORT"] = str(worker.port)
                    env["CHUFALA_TEST_GRAPH_TMP"] = folder
                    subprocess.run(
                        [
                            mvn,
                            "-o",
                            "-B",
                            "--no-transfer-progress",
                            "-Dtest=BudgetBrowserIT"
                            if browser
                            else "-Dtest=BudgetWorkflowReplayIT",
                            "-Dsurefire.failIfNoSpecifiedTests=false",
                            "test",
                        ],
                        cwd=ROOT.parent / "chufala-backend",
                        env=env,
                        check=True,
                        timeout=360,
                    )
                    calls = lab.scalar(
                        "SELECT count(*) FROM budget_operation WHERE call_id IS NOT NULL"
                    )
                    # 浏览器另有一笔普通 v2 对照，同一合成供应商，未进入图操作表。
                    assert calls > 0 and calls + int(browser) == lab.count()
                    print(
                        "P6" if browser else "P5b",
                        "PostgreSQL",
                        lab.scalar("SHOW server_version"),
                        "graph calls",
                        calls,
                        "total",
                        lab.count(),
                    )
                    print(
                        db.execute(
                            "SELECT phase,count(*) FROM budget_operation GROUP BY phase"
                        ).fetchall()
                    )


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    modes = parser.add_mutually_exclusive_group(required=True)
    modes.add_argument("--workflow", action="store_true")
    modes.add_argument("--browser", action="store_true")
    parser.add_argument("--dual", action="store_true")
    args = parser.parse_args()
    if args.dual and not args.browser:
        parser.error("--dual requires --browser")
    workflow(args.browser, args.dual)
