"""P6 browser checks. Static build plus local /api proxy, or synthetic fault injection only."""

import argparse
import http.client
import itertools
import json
import mimetypes
import os
import re
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import unquote, urlsplit

from playwright.sync_api import expect, sync_playwright

ROOT = Path(__file__).resolve().parents[2]
DIST = (ROOT / "chufala-frontend" / os.getenv("GUIDE_DIST", "dist")).resolve()
OUT = ROOT / "target" / "p6-browser"
API = "/api/agent/interactive-plans"


class Preview(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        path = unquote(urlsplit(self.path).path)
        if path.startswith("/api/") and self.server.upstream:
            conn = http.client.HTTPConnection("127.0.0.1", next(self.server.upstream), timeout=55)
            try:
                body = self.rfile.read(int(self.headers.get("Content-Length", "0")))
                headers = {
                    k: v for k, v in self.headers.items() if k.lower() not in ("host", "connection", "origin")
                }
                conn.request(self.command, self.path[4:], body, headers)
                response = conn.getresponse()
                self.send_response(response.status)
                for k, v in response.getheaders():
                    if k.lower() not in ("connection", "transfer-encoding"):
                        self.send_header(k, v)
                self.end_headers()
                while chunk := response.read1(65536):
                    self.wfile.write(chunk)
            except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
                pass
            finally:
                conn.close()
            return
        file = (
            DIST / ("index.html" if path in ("/", "/guide", "/share", "/login", "/flight") else path.lstrip("/"))
        ).resolve()
        if not file.is_relative_to(DIST) or not file.is_file():
            return self.send_error(404)
        self.send_response(200)
        self.send_header(
            "Content-Type",
            "application/javascript"
            if file.suffix == ".js"
            else mimetypes.guess_type(file)[0] or "application/octet-stream",
        )
        self.end_headers()
        try:
            self.wfile.write(file.read_bytes())
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
            pass  # 关闭页面或切账号时可能中断静态资源加载。

    do_POST = do_DELETE = do_GET


def probe(step):
    path = Path(os.environ["BUDGET_FIXTURE_DIR"]) / "probe"
    tmp = path.with_suffix(".tmp")
    tmp.write_text(step, encoding="ascii")
    tmp.rename(path)
    for _ in range(600):
        if not path.exists():
            return
        time.sleep(0.05)
    raise AssertionError("probe timeout")


def new_context(browser, width):
    context = browser.new_context(
        viewport={"width": width, "height": 900 if width > 400 else 844},
        timezone_id="Asia/Shanghai",
        service_workers="block",
    )
    context.set_default_timeout(12000)
    context.route(
        "**/*", lambda route: route.continue_() if route.request.url.startswith(origin + "/") else route.abort()
    )
    context.on("page", lambda page: page.on("pageerror", lambda error: errors.append(str(error))))
    return context


def login(context, uid=17):
    page = context.new_page()
    if args.peer:
        # Only pass the synthetic page session to the local process driving failover.
        def capture(request):
            if urlsplit(request.url).path == API + "/capabilities":
                bearer = request.headers["authorization"]
                assert bearer.startswith("Bearer ")
                (Path(os.environ["BUDGET_FIXTURE_DIR"]) / f"session-{uid}").write_text(bearer, encoding="ascii")

        page.on("request", capture)
    page.goto(origin + "/login")
    page.locator("#email-input").fill(f"guest{uid}@example.invalid")
    page.locator("#password-input").fill(os.environ["BUDGET_FIXTURE_PASSWORD"])
    page.locator(".login-button").click()
    page.wait_for_url(origin + "/")
    page.goto(origin + "/guide")
    expect(page.locator(".user-name")).to_have_text(f"旅客{uid}")
    return page


def shot(page, name):
    assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")
    target = page.locator(".preview")
    if target.count():
        expect(page.locator(".el-overlay:visible")).to_have_count(0)
        if target.locator(".choose").count():
            expect(target.locator("h1")).to_be_focused()
        assert target.evaluate("el => el.scrollWidth <= el.clientWidth + 1")
    page.screenshot(path=OUT / f"{name}-{page.viewport_size['width']}.png", full_page=True, animations="disabled")


def button(page, name):
    if name in ("选择换住宿", "选择换景点"):
        return page.get_by_role("button", name=name + " 费用齐全且未超预算时自动保存", exact=True)
    return page.get_by_role("button", name=name, exact=True)


def fill(page, amount, ordinary=False):
    page.locator(".destination input").fill("杭州")
    for selector, value in [(".departure", "2030-04-01"), (".days", "2"), (".budget", str(amount))]:
        field = page.locator(".input-card " + selector + " input").first
        field.fill(value)
        field.press("Enter")
        field.press("Tab")
    page.locator("details.interests summary").first.click()
    page.locator(".interests .el-checkbox.is-checked").first.click()
    page.locator("details.constraints summary").click()
    page.locator("input.must").fill("湖畔展馆")
    if ordinary:
        page.locator(".generate-btn").click()
    else:
        page.locator(".interactive-entry summary").click()
        page.locator(".interactive-entry .budget-start").click()


def saved(page, amount):
    expect(page.locator(".saved")).to_contain_text("已保存")
    expect(page.locator("#budget-amounts")).to_contain_text(f"¥{amount}")
    expect(page.locator(".day-nav button").filter(has_text="编辑路线")).to_be_visible()
    expect(page.locator(".travel-planner")).to_contain_text("湖畔展馆")


def first(page, amount=1000):
    page.goto(origin + "/guide")
    start = time.monotonic()
    fill(page, amount)
    expect(page.locator(".preview .choose")).to_have_count(2, timeout=15000)
    print("first display including form ms", round((time.monotonic() - start) * 1000), flush=True)
    expect(page.locator(".preview")).to_contain_text("¥1,110")
    expect(page.locator(".preview")).to_contain_text("近湖旅店 换为 远湖旅店")
    expect(page.locator(".preview")).to_contain_text("江南展馆 换为 河畔展馆")
    expect(page.locator(".preview h1")).to_be_focused()
    expect(page.locator(".saved, .result-banner")).to_have_count(0)
    probe("wait")
    shot(page, "choice")


def two(page, accept):
    first(page, 800)
    button(page, "选择换住宿").click()
    expect(page.locator(".preview")).to_contain_text("草稿 d2")
    expect(page.locator(".choose")).to_have_count(1)
    button(page, "选择换景点").click()
    expect(page.locator(".preview")).to_contain_text("草稿 d3")
    expect(page.locator(".preview")).to_contain_text("已调整 2 / 2 次")
    expect(page.locator(".choose")).to_have_count(1)
    probe("final")
    shot(page, "limit")
    if accept:
        button(page, "接受超支 ¥50 并保存").click()
        saved(page, 850)
        probe("saved")
    else:
        button(page, "取消规划").click()
        button(page, "确认取消").click()
        expect(page.locator(".preview h1")).to_have_text("已取消")
        probe("cancelled")


def live(browser):
    desktop = new_context(browser, 1440)
    mobile = new_context(browser, 390)
    tiny = new_context(browser, 320)
    streams, decisions, creates, deletes, histories, ordinary = [], [], [], [], [], []

    def observe(request):
        path = urlsplit(request.url).path
        if path.startswith("/api/agent/progress/"):
            ordinary.append(path.split("/")[-1])
        if path.startswith(API) and path.endswith("/events"):
            assert request.headers.get("authorization", "").startswith("Bearer ")
            assert request.headers.get("last-event-id", "").isdigit()
            streams.append(path)
        if request.method == "POST" and path == API:
            creates.append(request.post_data_json)
        if path.endswith("/decisions"):
            decisions.append(request.post_data_json)
        if request.method == "DELETE":
            deletes.append(path)
        if re.fullmatch("/api/agent/plan/[0-9]+", path):
            histories.append(path)

    for context in (desktop, mobile, tiny):
        context.on("request", observe)
    page = login(desktop)
    expect(page.locator(".task-btn")).to_be_visible()
    assert not page.locator(".interactive-entry").count()
    fill(page, 1000, True)
    saved(page, 990)
    assert not creates
    probe("ordinary")
    page.evaluate("""id => sessionStorage.setItem('chufala:planning-task', JSON.stringify({
      taskId:id,plan:{destination:'旧缓存不可见'}
    }))""", ordinary[0])
    page.reload()
    saved(page, 990)
    assert not page.evaluate("sessionStorage.getItem('chufala:planning-task')")
    print("v2 990, graph resume disabled", flush=True)
    first(page)
    button(page, "选择换住宿").click()
    saved(page, 990)
    expect(page.locator(".lodging h3").first).to_have_text("远湖旅店")
    probe("saved")
    first(page)
    page.close()
    if args.peer:
        probe("stop-owner")
    phone = login(mobile)
    phone.locator(".task-btn").click()
    phone.locator(".history-item").filter(has_text="待选择").first.click()
    expect(phone.locator(".choose")).to_have_count(2)
    shot(phone, "restored")
    with phone.expect_response(lambda res: res.url.endswith("/decisions") and res.status == 202):
        button(phone, "选择换景点").click()
    mobile.set_offline(True)
    phone.wait_for_timeout(1300)
    mobile.set_offline(False)
    saved(phone, 970)
    expect(phone.locator(".lodging h3").first).to_have_text("近湖旅店")
    expect(phone.locator(".travel-planner")).to_contain_text("河畔展馆")
    probe("saved")
    shot(phone, "saved")
    plan = histories[-1].split("/")[-1]
    phone.locator(".budget-entry").click()
    expect(phone.locator(".breakdown")).to_contain_text("费用构成")
    phone.keyboard.press("Escape")
    with phone.expect_response(lambda res: res.url.endswith("/weather")):
        button(phone, "刷新天气").click()
    button(phone, "编辑路线").click()
    phone.locator(".stepper input").first.fill("75")
    button(phone, "复核整份行程").click()
    button(phone, "确认保存新版").click()
    expect(phone.locator(".saved")).to_contain_text("第 2 版")
    phone.locator(".day-nav").get_by_text("旅行顾问").click()
    expect(phone.locator(".reference")).to_contain_text("第 2 版")
    expect(phone.locator(".reference .rain")).to_be_visible()
    phone.goto(origin + "/share?id=" + plan)
    expect(phone.locator(".trip-eyebrow")).to_contain_text("第 2 版")
    expect(phone.locator("#share-card")).to_contain_text("河畔展馆")
    print("A/B, cross-device, offline, weather, edit, reference, share passed", flush=True)
    page = desktop.new_page()
    two(page, True)
    small = login(tiny)
    two(small, False)
    first(small)
    probe("expire")
    button(small, "刷新状态").click()
    expect(small.locator(".preview h1")).to_have_text("已过期")
    probe("expired")
    first(page)
    second = desktop.new_page()
    second.goto(origin + "/guide")
    second.locator(".task-btn").click()
    second.locator(".history-item").filter(has_text="待选择").first.click()
    expect(second.locator(".choose")).to_have_count(2)
    probe("price")
    probe("off")
    button(page, "选择换景点").click()
    expect(page.locator(".preview")).to_contain_text("原选择已失效")
    expect(page.locator(".preview")).to_contain_text("现为 ¥990")
    probe("final")
    shot(page, "price")
    # The other tab still holds d1. Either focus or the 409 must switch it to d2.
    if button(second, "选择换住宿").count():
        button(second, "选择换住宿").click()
    expect(second.locator(".preview")).to_contain_text("草稿 d2")
    probe("final")
    second.close()
    page.close()
    phone.goto(origin + "/guide")
    phone.locator(".task-btn").click()
    assert not phone.locator(".interactive-entry").count()
    phone.locator(".history-item").filter(has_text="待确认").first.click()
    expect(button(phone, "确认新估算并保存")).to_be_visible()
    shot(phone, "reconfirm")
    button(phone, "确认新估算并保存").click()
    saved(phone, 990)
    expect(phone.locator(".travel-planner")).to_contain_text("江南展馆")
    probe("saved")
    assert decisions[-1]["baseDraftVersion"] == 2
    for k in ("interactionId", "optionId", "requestId"):
        assert decisions[-1][k] != decisions[-2][k]
    assert len(creates) == 6 and len(deletes) == 1 and streams
    other = new_context(browser, 390)
    guest = login(other, 18)
    guest.locator(".task-btn").click()
    expect(guest.get_by_text("暂无预算任务")).to_be_visible()
    guest.keyboard.press("Escape")
    guest.locator(".history-btn").click()
    expect(guest.get_by_text("暂无历史记录")).to_be_visible()
    if args.peer:
        for uid in range(19, 22):
            account = new_context(browser, 390)
            login(account, uid).locator(".task-btn").wait_for()
            account.close()
    print(
        "P6 live",
        len(creates),
        "creates",
        len(decisions),
        "decisions",
        len(deletes),
        "cancel",
        len(streams),
        "streams",
        "expired, reprice, old tab, rollout off, owner passed",
        flush=True,
    )


class Faults:
    def __init__(self, context):
        path = ROOT / "chufala-backend/chufala-web/src/test/resources/budget/contract/public.json"
        self.samples = {k: v["body"] for k, v in json.loads(path.read_text(encoding="utf-8")).items()}
        self.task = self.samples["created"]["data"]["taskId"]
        self.creates, self.decisions, self.deletes, self.streams, self.reads = [], [], [], [], []
        self.view = self.progress(1)
        self.enabled, self.found = True, False
        self.scenario = "lost"
        self.snapshots = 0
        self.silent = None
        context.route("**/api/**", self.handle)

    def progress(self, seq, status="RUNNING"):
        return dict(
            self.samples["complete"]["data"],
            status=status,
            actions=["cancel"] if status == "RUNNING" else [],
            stage="Budget" if status == "RUNNING" else "Save",
            draftVersion=0 if status == "RUNNING" else 2,
            revisionCount=0 if status == "RUNNING" else 1,
            eventSeq=str(seq),
            planId=None,
            version=None,
        )

    def handle(self, route):
        request = route.request
        path = urlsplit(request.url).path
        token = request.headers.get("authorization")

        def ok(data):
            return route.fulfill(json={"code": 0, "message": "成功", "data": data})

        def frame(event, body):
            return f"id:{body['eventSeq']}\nevent:{event}\ndata:{json.dumps(body)}\n\n"

        if path == "/api/user/info":
            return ok(
                {
                    "id": "18" if token == "Bearer second" else "17",
                    "username": "乙" if token == "Bearer second" else "甲",
                }
            )
        if not path.startswith(API):
            if re.fullmatch("/api/agent/plan/[0-9]+", path):
                self.reads.append(path)
                return ok(
                    {
                        "planId": path.split("/")[-1],
                        "version": 1,
                        "destination": "杭州",
                        "budget": 1000,
                        "startDate": "2030-04-01",
                        "people": 2,
                        "dayNum": 2,
                        "dailySchedules": [],
                        "planning": {"workflow": "budget-lg-v1"},
                        "budgetSummary": {"total": 970},
                    }
                )
            return ok([])
        if path.endswith("/capabilities"):
            if self.scenario == "absent":
                return route.fulfill(status=404, json={})
            return ok(
                dict(
                    self.samples["capabilities"]["data"],
                    canResume=True,
                    canCreate=self.enabled and token != "Bearer second",
                )
            )
        if path == API and request.method == "GET":
            if self.scenario == "absent":
                return route.fulfill(status=404, json={})
            if self.scenario == "list-error":
                return route.fulfill(status=503, json={})
            if "createRequestId" in request.url:
                assert self.creates[0]["requestId"] in request.url
            if self.found and token != "Bearer second":
                return route.fulfill(json=self.samples["list"])
            return ok({"items": [], "nextCursor": None})
        assert token == "Bearer first"
        if path == API:
            self.creates.append(request.post_data_json)
            if len(self.creates) == 1:
                self.found = self.scenario == "found"
                return route.abort()
            self.found = True
            return route.fulfill(status=202, json=self.samples["created"])
        assert path.startswith(API + "/" + self.task)
        if request.method == "DELETE":
            self.deletes.append(request.headers["idempotency-key"])
            if len(self.deletes) == 1:
                return route.abort()
            self.view = self.progress(9007199254741007, "CANCELLED")
            return route.fulfill(json=self.samples["cancelled"])
        if path.endswith("/decisions"):
            self.decisions.append(request.post_data_json)
            if len(self.decisions) == 1:
                return route.abort()
            if len(self.decisions) == 2:
                self.view = dict(self.samples["priceCard"]["data"], eventSeq="9007199254740998")
                return route.fulfill(status=409, json=self.samples["oldPriceCard"])
            self.scenario = "stale-after-acceptance"
            return route.fulfill(
                status=202,
                json=dict(
                    self.samples["accepted"],
                    data=dict(self.samples["accepted"]["data"], baseDraftVersion=2, eventSeq="9007199254740999"),
                ),
            )
        if path.endswith("/events"):
            self.streams.append(request.headers.get("last-event-id"))
            if self.scenario == "unauthorized":
                return route.fulfill(status=401)
            if self.scenario == "silent":
                self.view = self.samples["waiting"]["data"]
                self.silent = route
                return
            if len(self.streams) == 1:
                body = (
                    frame("progress", self.progress(2)) * 2
                    + frame("progress", self.progress(1))
                    + "id:3\nevent:complete\ndata:{"
                )
            elif len(self.streams) == 2:
                self.view = self.samples["waiting"]["data"]
                body = frame("progress", self.progress(4))
            elif len(self.streams) == 3:
                body = "id:9007199254741001\nevent:complete\ndata:"
            else:
                self.view = dict(self.samples["complete"]["data"], eventSeq="9007199254741001")
                body = frame("snapshot", self.view)
            return route.fulfill(content_type="text/event-stream", body=body)
        self.snapshots += 1
        if self.scenario == "stale-after-acceptance":
            self.scenario = "saving"
            stale = self.view
            self.view = self.progress(9007199254741000, "SAVING")
            return ok(stale)
        if self.scenario == "deadline":
            if self.snapshots == 1:
                end = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(time.time() + 3))
                return ok(dict(self.samples["waiting"]["data"], expiresAt=end))
            return ok(self.progress(9007199254740994, "EXPIRED"))
        return ok(self.view)


def fake(browser, width):
    context = new_context(browser, width)
    faults = Faults(context)
    page = context.new_page()
    page.add_init_script("""
      if(!localStorage.token) {
        localStorage.token = JSON.stringify({accessToken:'first',refreshToken:'fake'})
        localStorage.userInfo = JSON.stringify({info:{id:'17',username:'甲'}})
        sessionStorage['chufala:planning-task'] = JSON.stringify({taskId:'old',plan:{destination:'前账号表单'}})
      }
    """)
    return page, faults


def mock(browser):
    for width in (1440, 390, 320):
        page, f = fake(browser, width)
        page.goto(origin + "/guide")
        expect(page.locator(".destination input")).to_have_value("张家界")
        page.locator(".task-btn").click()
        expect(page.get_by_text("暂无预算任务")).to_be_visible()
        shot(page, "empty")
        page.keyboard.press("Escape")
        f.scenario = "list-error"
        page.locator(".task-btn").click()
        expect(button(page, "任务读取失败，重新加载")).to_be_visible()
        f.scenario = "lost"
        button(page, "任务读取失败，重新加载").click()
        expect(page.get_by_text("暂无预算任务")).to_be_visible()
        page.keyboard.press("Escape")
        fill(page, 1000)
        expect(button(page, "重试原请求")).to_be_visible()
        shot(page, "retry")
        button(page, "重试原请求").click()
        expect(page.locator(".choose")).to_have_count(2)
        assert f.creates[0] == f.creates[1] and f.streams == ["1", "2"]
        assert not f.reads and not f.deletes
        button(page, "选择换景点").click()
        expect(page.locator(".chosen")).to_contain_text("只换景点")
        expect(button(page, "选择换景点")).to_be_enabled()
        if width == 390:
            page.reload()
            expect(page.locator(".choose")).to_have_count(2)
            assert len(f.decisions) == 1
        button(page, "选择换景点").click()
        expect(button(page, "确认新估算并保存")).to_be_visible()
        assert f.decisions[0] == f.decisions[1] and not f.reads
        button(page, "确认新估算并保存").click()
        expect(page.locator(".preview")).to_contain_text("暂时无法核对最新进度")
        assert not page.locator(".choose").count() and not f.reads
        button(page, "刷新状态").click()
        expect(page.locator(".preview h1")).to_have_text("正在保存")
        assert not page.locator(".saved").count() and not f.reads
        expect(page.locator(".saved")).to_contain_text("已保存")
        assert f.streams == ["1", "2", "9007199254741000", "9007199254741000"]
        assert len(f.decisions) == 3 and f.decisions[-1]["baseDraftVersion"] == 2
        assert len(f.reads) == 1 and not f.deletes
        page.context.close()
        print(
            "P6 mock",
            width,
            "empty/error/retry, partial, duplicate, reordered, gap, price, 202, saved",
            flush=True,
        )
    page, f = fake(browser, 390)
    f.scenario = "found"
    f.view = f.samples["missing"]["data"]
    page.goto(origin + "/guide")
    fill(page, 1000)
    expect(page.locator(".preview")).to_contain_text("第1晚房价")
    assert len(f.creates) == 1 and not f.streams
    assert set(json.loads(page.evaluate("sessionStorage['chufala:budget:17']"))) == {"taskId", "eventSeq"}
    page.evaluate("sessionStorage.clear()")
    f.enabled = False
    page.reload()
    page.locator(".task-btn").click()
    page.locator(".history-item").first.click()
    expect(page.locator(".preview")).to_contain_text("接受缺项并保存")
    for attempt in range(2):
        if attempt:
            expect(button(page, "取消规划")).to_be_enabled()
            page.reload()
        button(page, "取消规划").click()
        button(page, "确认取消").click()
    expect(page.locator(".preview h1")).to_have_text("已取消")
    assert len(f.deletes) == 2 and f.deletes[0] == f.deletes[1] and not f.reads
    page.context.close()
    page, f = fake(browser, 390)
    f.scenario = "deadline"
    f.found = True
    page.goto(origin + "/guide")
    page.locator(".task-btn").click()
    page.locator(".history-item").first.click()
    expect(page.locator(".choose")).to_have_count(2)
    expect(page.locator(".preview h1")).to_have_text("已过期")
    assert f.snapshots == 2 and not (f.streams or f.deletes or f.decisions or f.reads)
    page.context.close()
    page, f = fake(browser, 1440)
    f.scenario = "silent"
    f.found = True
    page.goto(origin + "/guide")
    page.locator(".task-btn").click()
    page.locator(".history-item").first.click()
    expect(page.locator(".preview h1")).to_have_text("正在规划")
    shot(page, "loading")
    expect(page.locator(".choose")).to_have_count(2, timeout=22000)
    assert f.snapshots == 2 and len(f.streams) == 1
    f.silent.abort()
    other = page.context.new_page()
    other.goto(origin + "/flight")
    other.evaluate("""() => {
      localStorage.userInfo = JSON.stringify({info:{id:'18',username:'乙'}})
      localStorage.token = JSON.stringify({accessToken:'second',refreshToken:'fake'})
    }""")
    expect(page.locator(".user-name")).to_have_text("乙")
    expect(page.locator(".preview")).to_have_count(0)
    expect(page.locator(".destination input")).to_have_value("张家界")
    assert not page.locator(".interactive-entry,.resume").count() and not f.deletes
    page.context.close()
    page, f = fake(browser, 320)
    f.scenario = "absent"
    page.goto(origin + "/guide", wait_until="networkidle")
    assert not page.locator(".interactive-entry,.task-btn").count()
    expect(page.locator(".generate-btn")).to_be_visible()
    f.scenario = "unauthorized"
    f.found = True
    page.reload()
    page.locator(".task-btn").click()
    page.locator(".history-item").first.click()
    page.wait_for_url(origin + "/login")
    assert not f.deletes and len(f.streams) == 1
    page.context.close()
    print(
        "P6 mock create lookup, missing, clear cache, cancel retry, silence, account switch, route off, 401 passed",
        flush=True,
    )


def rollback(browser):
    page = login(new_context(browser, 390))
    page.goto(origin + "/share?id=" + os.environ["BUDGET_EDITED_PLAN"])
    expect(page.locator(".trip-eyebrow")).to_contain_text("第 2 版")
    expect(page.locator("#share-card")).to_contain_text("河畔展馆")
    shot(page, "old-share")
    page.goto(origin + "/guide")
    assert not page.locator(".interactive-entry").count()
    fill(page, 1000, True)
    saved(page, 990)
    shot(page, "old-v2")
    print("old artifact reads v2 edit and saves ordinary 990", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    modes = parser.add_mutually_exclusive_group(required=True)
    modes.add_argument("--live", type=int)
    modes.add_argument("--mock", action="store_true")
    parser.add_argument("--peer", type=int)
    parser.add_argument("--rollback", action="store_true")
    args = parser.parse_args()
    if args.peer or args.rollback:
        assert args.live
        OUT = ROOT / "target" / "p7-browser"
    assert __debug__ and (DIST / "index.html").is_file()
    OUT.mkdir(parents=True, exist_ok=True)
    errors = []
    with ThreadingHTTPServer(("127.0.0.1", 0), Preview) as server:
        server.upstream = itertools.cycle([args.live, args.peer or args.live]) if args.live else None
        origin = f"http://127.0.0.1:{server.server_port}"
        threading.Thread(target=server.serve_forever, daemon=True).start()
        with sync_playwright() as pw:
            browser = pw.chromium.launch(channel="chrome", headless=True, args=["--no-proxy-server"])
            try:
                if args.mock:
                    mock(browser)
                elif args.rollback:
                    rollback(browser)
                else:
                    live(browser)
                assert not errors, errors
            except Exception:
                for context in browser.contexts:
                    for page in context.pages:
                        if not page.is_closed():
                            print(
                                urlsplit(page.url).path,
                                page.locator("body").inner_text()[:850],
                                errors,
                                flush=True,
                            )
                raise
            finally:
                browser.close()
                server.shutdown()
