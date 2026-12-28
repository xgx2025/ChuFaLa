"""Disposable process topology for budget_replay --dual. No application profiles or real keys."""

import http.client
import importlib
import json
import os
import shutil
import socket
import subprocess as sp
import sys
import threading
import time
import zipfile
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from uuid import uuid4

import httpx
import psycopg
from budget_http import Worker, port
from fixtures import ROOT
from psycopg.conninfo import make_conninfo

BACKEND = ROOT.parent / "chufala-backend"
BASE = "60e26ca851300710cd068875fbc66472034f771d"
HOST = "127.0.0.1"


def stop(proc):
    if proc.poll() is None:
        proc.kill()
    proc.wait(10)


def ready(proc, address, route, status):
    with httpx.Client(trust_env=False, timeout=2) as client:
        for _ in range(240):
            if proc.poll() is not None:
                raise RuntimeError(f"process exited: {proc.returncode}")
            try:
                if client.get(f"http://{HOST}:{address}" + route).status_code == status:
                    return
            except httpx.TransportError:
                pass
            time.sleep(0.25)
    raise TimeoutError(route)


class Gate:
    """Pause one real upstream call before dispatch or after receipt. Never fabricate a reply."""

    def __init__(self, step, phase):
        self.step = step
        self.phase = phase
        self.hit = threading.Event()
        self.release = threading.Event()
        self.drop = False
        self.data = {}
        self.node = -1
        self.status = 0

    def wait(self):
        assert self.hit.wait(20), (self.step, self.phase)
        return self.data["operation"]

    def open(self, drop=False):
        self.drop = drop
        self.release.set()


class Links:
    def __init__(self):
        self.lock = threading.Lock()
        self.calls = []
        self.timings = []
        self.gates = []
        self.targets = [0, 1]
        self.race = None
        self.contenders = set()

    def arm(self, step, phase="after"):
        gate = Gate(step, phase)
        self.gates.append(gate)
        return gate

    def pause(self, node, action, data, phase, status=0):
        if action == "capabilities" and phase == "before" and self.race:
            race = self.race
            self.contenders.add(node)
            race.wait(2)
            return False
        op = data.get("operation", {})
        step = op.get("stepId") if action == "step" else action
        with self.lock:
            if phase == "after" and op:
                self.calls.append((node, action, op["operationId"], op["epoch"], status))
            for gate in self.gates:
                if (step, phase) == (gate.step, gate.phase) and not gate.hit.is_set():
                    gate.node, gate.data, gate.status = node, data, status
                    gate.hit.set()
                    break
            else:
                return False
        return not gate.release.wait(65) or gate.drop

    def proxy(self, node, workers, stack):
        links = self

        class Forward(BaseHTTPRequestHandler):
            def log_message(self, format, *args):
                pass

            def do_GET(self):
                body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
                data = json.loads(body) if body else {}
                action = self.path.split("/")[-1]
                target = workers[links.targets[node]]
                if links.pause(node, action, data, "before"):
                    return
                conn = http.client.HTTPConnection(HOST, target.port, timeout=80)
                try:
                    headers = {
                        k: v
                        for k, v in self.headers.items()
                        if k.lower() not in ("host", "connection", "upgrade", "http2-settings")
                    }
                    start = time.monotonic()
                    conn.request(self.command, self.path, body, headers)
                    response = conn.getresponse()
                    payload = response.read()
                    if response.status == 200 and action != "capabilities":
                        step = (
                            data.get("operation", {}).get("stepId") if action == "step" else action
                        )
                        links.timings.append((step, round((time.monotonic() - start) * 1000)))
                    if links.pause(node, action, data, "after", response.status):
                        return
                    self.send_response(response.status)
                    self.send_header(
                        "Content-Type", response.getheader("Content-Type") or "application/json"
                    )
                    self.send_header("Content-Length", str(len(payload)))
                    self.end_headers()
                    self.wfile.write(payload)
                except (OSError, http.client.HTTPException):
                    links.pause(node, action, data, "lost")
                finally:
                    conn.close()

            do_POST = do_GET

        server = stack.enter_context(ThreadingHTTPServer((HOST, 0), Forward))
        threading.Thread(target=server.serve_forever, daemon=True).start()
        stack.callback(server.shutdown)
        return server.server_port


class Cluster:
    def __init__(self, lab, env, stack: ExitStack):
        self.lab = lab
        self.path = lab.path
        self.stack = stack
        self.env = env
        self.links = Links()
        self.workers = []
        self.java = {}
        self.ports = [port(), port()]
        self.schema = "p7_" + uuid4().hex
        self.mysql = [
            "--no-defaults",
            "--protocol=tcp",
            "-h" + HOST,
            "-P" + env["CHUFALA_TEST_MYSQL_PORT"],
            "-uroot",
            "--default-character-set=utf8mb4",
        ]
        self.sql_env = dict(os.environ, MYSQL_PWD=env["CHUFALA_TEST_MYSQL_PASSWORD"])
        self.db = lab.db

    def query(self, sql, schema=None):
        result = sp.run(
            ["mysql", *self.mysql, "-NBr", "--binary-mode", schema or self.schema],
            input=sql if isinstance(sql, bytes) else sql.encode(),
            env=self.sql_env,
            stdout=sp.PIPE,
            check=True,
            timeout=45,
        )
        return result.stdout.decode().strip()

    def backup(self, suffix):
        copy = self.schema + suffix
        dump = sp.check_output(
            [
                "mysqldump",
                *self.mysql,
                "--single-transaction",
                "--no-tablespaces",
                "--set-gtid-purged=OFF",
                "--hex-blob",
                self.schema,
            ],
            env=self.sql_env,
        )
        self.create_schema(copy)
        self.query(dump, copy)
        return copy

    def create_schema(self, name):
        self.query("CREATE DATABASE " + name + " CHARACTER SET utf8mb4", "information_schema")
        self.stack.callback(self.query, "DROP DATABASE " + name, "information_schema")

    def migrate(self):
        # Never run a DROP-bearing full script against a caller-supplied database.
        assert self.env["CHUFALA_TEST_MYSQL_PASSWORD"]
        with socket.create_connection(
            (HOST, int(self.env["CHUFALA_TEST_REDIS_PORT"])), timeout=3
        ) as redis:
            redis.sendall(b"*2\r\n$4\r\nINFO\r\n$8\r\nkeyspace\r\n")
            with redis.makefile("rb") as stream:
                size = stream.readline()
                assert size.startswith(b"$")
                assert stream.read(int(size[1:])).strip() == b"# Keyspace", (
                    "requires empty disposable Redis"
                )
        assert self.query("SELECT LEFT(VERSION(),2)", "information_schema") == "8."
        assert (
            self.query(
                """SELECT COUNT(*) FROM schemata WHERE schema_name
            NOT IN ('mysql','information_schema','performance_schema','sys')""",
                "information_schema",
            )
            == "0"
        )
        self.create_schema(self.schema)
        old = sp.check_output(
            ["git", "show", BASE + ":chufala-backend/db/chufala_db.sql"], cwd=ROOT
        )
        assert b"plan_run_admission" not in old
        self.query(old)
        self.query("""INSERT INTO plan_history(id,user_id,start_date,destination,day_num,people,budget,plan_result)
                      VALUES(81,900,'2030-04-01','HZ',2,2,1000,'{}')""")
        pre = self.backup("_before")
        check = "SELECT id FROM plan_history WHERE task_id IS NULL"
        assert self.query(check, pre) == "81"
        self.query((BACKEND / "db/migration/20261226_plan_run.sql").read_bytes())
        assert self.query(check) == "81"
        assert self.query("SHOW TABLES LIKE 'plan_run%'").count("plan_run") == 7
        print("migration: restored baseline, 7 new tables, legacy NULL task retained", flush=True)

    def prepare(self):
        self.migrate()
        self.maven(
            BACKEND, "-Dtest=BudgetDualIT", "-Dsurefire.failIfNoSpecifiedTests=false", "test"
        )
        self.password = (self.path / "password").read_text()
        for _ in range(2):
            worker = self.stack.enter_context(self.lab.worker())
            self.workers.append(worker)
        self.proxies = [self.links.proxy(i, self.workers, self.stack) for i in range(2)]
        for i in range(2):
            self.start_java(i)
        for i in range(2):
            self.check_java(i)
        assert self.workers[0].headers != self.workers[1].headers
        pids = [p.pid for p in self.java.values()] + [w.proc.pid for w in self.workers]
        assert len(set(pids)) == 4
        print("two JVM + two Uvicorn pids", pids, flush=True)

    def maven(self, cwd, *args):
        mvn = shutil.which("mvn")
        assert mvn
        sp.run(
            [mvn, "-o", "-B", "--no-transfer-progress", *args],
            cwd=cwd,
            timeout=240,
            env=dict(
                self.env, CHUFALA_TEST_SCHEMA=self.schema, CHUFALA_TEST_GRAPH_TMP=str(self.path)
            ),
            check=True,
        )

    def launch(self, name, cmd, cwd, env):
        with (self.path / (name + ".log")).open("ab") as log:
            proc = sp.Popen(cmd, cwd=cwd, env=env, stdout=log, stderr=sp.STDOUT)
        self.stack.callback(stop, proc)
        return proc

    def start_java(self, node):
        self.java[node] = self.launch(
            "java" + str(node),
            [
                "java",
                "-Xmx384m",
                "-XX:ActiveProcessorCount=4",
                "-cp",
                str(self.path / "cp.jar"),
                "com.hope.chufala.BudgetDualIT",
                str(self.path),
                str(self.ports[node]),
                str(self.proxies[node]),
            ],
            BACKEND / "chufala-web",
            os.environ,
        )

    def check_java(self, node):
        ready(self.java[node], self.ports[node], "/agent/interactive-plans", 401)

    def restart_python(self, node):
        worker = self.workers[node]
        headers = worker.headers
        worker.close()
        new = Worker(self.lab, address=worker.port)
        self.stack.callback(new.close)
        assert new.headers != headers
        self.workers[node] = new
        return headers

    def flags(self, create, resume=True):
        for key, value in (("create", create), ("resume", resume)):
            if value:
                (self.path / key).touch()
            else:
                (self.path / key).unlink(missing_ok=True)

    def backup_graph(self):
        module = importlib.import_module("pgserver").__file__
        assert module
        pg = Path(module).parent / "pginstall/bin"
        suffix = ".exe" if os.name == "nt" else ""
        backup = self.path / "graph.dump"
        sp.run(
            [pg / ("pg_dump" + suffix), "-Fc", "-f", backup, self.lab.env["AI_BUDGET_GRAPH_DSN"]],
            check=True,
        )
        self.db.execute("CREATE DATABASE restored TEMPLATE template0")
        dsn = make_conninfo(self.lab.env["AI_BUDGET_GRAPH_DSN"], dbname="restored")
        sp.run([pg / ("pg_restore" + suffix), "--exit-on-error", "-d", dsn, backup], check=True)
        with psycopg.connect(dsn) as restored:
            for table in (
                "budget_task",
                "budget_operation",
                "checkpoints",
                "checkpoint_writes",
                "checkpoint_blobs",
            ):
                query = f"SELECT to_jsonb(t) FROM {table} t ORDER BY 1"
                assert self.db.execute(query).fetchall() == restored.execute(query).fetchall()
        print("PostgreSQL backup: five restored tables equal", flush=True)

    def old_jar(self):
        base = self.path / "old"
        zip_path = self.path / "old.zip"
        sp.run(
            [
                "git",
                "archive",
                "--format=zip",
                "-o",
                zip_path,
                BASE,
                "chufala-backend/pom.xml",
                "chufala-backend/chufala-common",
                "chufala-backend/chufala-web",
                "chufala-ai/src",
                "chufala-ai/tests/fixtures.py",
            ],
            cwd=ROOT.parent,
            check=True,
        )
        with zipfile.ZipFile(zip_path) as archive:
            assert not any(
                p.endswith(("application.yml", "application.properties", ".env"))
                or ".workbuddy/" in p
                for p in archive.namelist()
            )
            archive.extractall(base)
        self.maven(base / "chufala-backend", "-DskipTests", "package")
        return base / "chufala-backend/chufala-web/target/chufala-web-0.0.1-SNAPSHOT.jar"

    def old_process(self, schema):
        jar = self.old_jar()
        with zipfile.ZipFile(jar) as archive:
            assert not any("BudgetScheduler" in p for p in archive.namelist())
        address, upstream = port(), port()
        old_ai = self.path / "old/chufala-ai"
        env = dict(
            os.environ, PYTHONPATH=os.pathsep.join(str(old_ai / p) for p in ("src", "tests"))
        )
        old = self.launch(
            "legacy",
            [sys.executable, "-m", "budget_legacy", str(upstream), str(self.path)],
            ROOT / "tests",
            env,
        )
        ready(old, upstream, "/ready", 200)
        overrides = {}
        env = dict(os.environ)
        for arg in json.loads((self.path / "args.json").read_text()):
            name, value = arg[2:].split("=", 1)
            if "." in name:
                overrides[name] = value.replace(self.schema, schema)
            else:
                env[name] = value
        overrides.update(
            {
                "server.port": address,
                "spring.config.location": "classpath:/application.yml.example[.yaml]",
                "ai.internal.url": f"http://{HOST}:{upstream}",
                "ai.internal.token": "test-only",
                "ai.chat.order-tools-enabled": False,
            }
        )
        env["SPRING_APPLICATION_JSON"] = json.dumps(overrides)
        java = self.launch(
            "rollback",
            ["java", "-Xmx384m", "-XX:ActiveProcessorCount=4", "-jar", str(jar)],
            self.path,
            env,
        )
        ready(java, address, "/agent/plan/history", 401)
        return address, java, old
