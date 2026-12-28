"""Explicit P5a cross-language wire test. No Java application or database scheduler."""

import os
import shutil
import subprocess

from fixtures import ROOT

pytest_plugins = ["budget_http"]


def test_jackson_through_python_graph(lab):
    calls = lab.count()
    with lab.worker() as crash:
        crash.fault("before-receipt")
        env = os.environ.copy()
        for name, worker in (("A", lab.a), ("B", lab.b), ("CRASH", crash)):
            env[f"CHUFALA_TEST_GRAPH_{name}"] = str(worker.port)
            env[f"CHUFALA_TEST_BOOT_{name}"] = worker.headers["X-AI-Owner"]
        mvn = shutil.which("mvn")
        assert mvn
        subprocess.run(
            [
                mvn,
                "-o",
                "-B",
                "--no-transfer-progress",
                "-Dtest=BudgetWireIT",
                "-Dsurefire.failIfNoSpecifiedTests=false",
                "test",
            ],
            cwd=ROOT.parent / "chufala-backend",
            env=env,
            check=True,
            timeout=180,
        )
        assert crash.proc.wait(5) == 37
    assert lab.count() == calls
