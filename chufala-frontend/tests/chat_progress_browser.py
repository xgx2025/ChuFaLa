"""Local Chrome regression for both chat entry points. No backend or provider needed."""

import json
import os
import queue
import threading
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlsplit

from playwright.sync_api import expect, sync_playwright

ROOT = Path(__file__).resolve().parents[1]
DIST = (ROOT / os.getenv("GUIDE_DIST", "dist")).resolve()
OUT = ROOT.parent / "target/chat-ui/screens"
CHAT = "/api/agent/chat"
NOW = "2030-04-01T09:00:00"


def frame(seq, event, data=""):
    if not isinstance(data, str):
        data = json.dumps(data, ensure_ascii=False)
    return f"id:{seq}\nevent:{event}\ndata:{json.dumps(data, ensure_ascii=False)}\n\n".encode()


class Run:
    def __init__(self, message, cid, mid):
        self.cid, self.mid = cid, mid
        self.question = {
            "role": "user",
            "id": str(int(mid) - 1),
            "content": message,
            "createTime": NOW,
        }
        self.row = {
            "role": "assistant",
            "id": mid,
            "conversationId": cid,
            "content": "",
            "createTime": NOW,
            "generationStatus": "GENERATING",
        }
        self.events = queue.Queue()
        self.events.put(frame(1, "ready"))

    def progress(self, seq, *pairs):
        steps = [p if isinstance(p, dict) else {"kind": p[0], "state": p[1]} for p in pairs]
        data = {"conversationId": self.cid, "messageId": self.mid, "steps": steps}
        self.row["progress"] = data
        self.events.put(frame(seq, "progress", data))

    def text(self, seq, text):
        self.row["content"] += text
        self.events.put(frame(seq, "delta", text))

    def end(self, seq, event="complete"):
        self.row["generationStatus"] = {
            "complete": "COMPLETED",
            "failed": "FAILED",
            "cancelled": "CANCELLED",
        }[event]
        self.events.put(frame(seq, event, "internal-secret" if event == "failed" else ""))
        self.events.put(None)


class Local(SimpleHTTPRequestHandler):
    def __init__(self, *args):
        super().__init__(*args, directory=str(DIST))

    def log_message(self, *args):
        pass

    def ok(self, data):
        body = json.dumps({"code": 0, "message": "成功", "data": data}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.end_headers()
        self.wfile.write(body)

    def stream(self, run, pending):
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("X-Message-Id", run.mid)
        self.send_header("X-Conversation-Id", run.cid)
        self.end_headers()
        try:
            while chunk := pending.get(timeout=25):
                self.wfile.write(chunk)
                self.wfile.flush()
        except (queue.Empty, ConnectionError):
            pass

    def do_GET(self):
        path = urlsplit(self.path).path
        if not path.startswith("/api/"):
            if path in ("/guide", "/flight"):
                self.path = "/index.html"
            return super().do_GET()
        other = self.headers.get("Authorization") == "Bearer second"
        if path == "/api/user/info":
            return self.ok(
                {"id": "18" if other else "17", "username": "旅客乙" if other else "旅客甲", "vip": 1}
            )
        if path.startswith("/api/agent/interactive-plans"):
            self.send_response(404)
            self.end_headers()
            return
        if not path.startswith(CHAT):
            return self.ok([])
        if other:
            if path != CHAT + "/history":
                self.server.unexpected.append(path)
            return self.ok([])
        if path == CHAT + "/history":
            return self.ok([{"id": "19", "title": "旧版对话", "createTime": NOW}])
        if path == CHAT + "/19":
            return self.ok(
                [
                    {
                        "role": "assistant",
                        "id": "81",
                        "content": "旧版回答仍可阅读",
                        "createTime": NOW,
                    }
                ]
            )
        key = path.split("/")[-1]
        if "/stream/" in path:
            self.server.replays.append((key, self.headers.get("Last-Event-ID")))
            run = self.server.runs[key]
            return self.stream(run, run.events)
        return self.ok(
            [
                row
                for run in self.server.runs.values()
                if run.cid == key
                for row in (run.question, run.row)
            ]
        )

    def do_POST(self):
        if self.path != CHAT:
            self.server.unexpected.append(self.path)
            return self.ok(None)
        data = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        n = len(self.server.runs)
        run = Run(
            data["message"],
            data.get("conversationId") or str(31 + n),
            str(9007199254740993 + 2 * n),
        )
        self.server.runs[run.mid] = run
        self.stream(run, run.events)

    def do_DELETE(self):
        self.server.stops.append(self.path)
        self.ok(None)


def check(browser, server, width, widget=False):
    origin = f"http://127.0.0.1:{server.server_port}"
    context = browser.new_context(
        viewport={"width": width, "height": 900 if width > 400 else 844},
        service_workers="block",
        timezone_id="Asia/Shanghai",
    )
    context.route(
        "**/*",
        lambda route: (
            route.continue_() if route.request.url.startswith(origin + "/") else route.abort()
        ),
    )
    context.add_init_script("""if (!localStorage.token) {
        localStorage.token = JSON.stringify({accessToken:'first',refreshToken:'fake'})
        localStorage.userInfo = JSON.stringify({info:{id:'17',username:'旅客甲',vip:1}})
    }""")
    page = context.new_page()
    page.set_default_timeout(8000)
    errors = []
    page.on("pageerror", lambda error: errors.append(str(error)))
    page.goto(origin + ("/flight" if widget else "/guide"), wait_until="networkidle")
    entry = (
        page.locator(".floating-btn")
        if widget
        else page.get_by_role("button", name="旅行顾问", exact=True)
    )
    entry.click()
    if not widget:
        page.locator(".model-picker .trigger").click()
        page.locator(".model-picker .option", has_text="DeepSeek").click()
        expect(page.locator(".model-picker .trigger")).to_have_text("DeepSeek")
    field = page.locator(".chat-input input" if widget else ".chat-input textarea")
    last = page.locator(".message.assistant" if widget else ".message-row.ai").last
    toggle = last.locator(".progress-toggle")
    history = last.locator(".reply-progress ol")
    progress = last.locator(".reply-progress")
    body = last.locator(".markdown-body")
    stop = last.get_by_role("button", name="停止生成")

    def send(text):
        field.fill(text)
        with page.expect_request(lambda req: req.method == "POST" and req.url == origin + CHAT):
            field.press("Enter")
        expect(stop).to_be_visible()
        return list(server.runs.values())[-1]

    def shot(name):
        assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")
        assert last.evaluate("el => el.scrollWidth <= el.clientWidth + 1")
        prefix = "widget" if widget else "guide"
        page.screenshot(path=OUT / f"{prefix}-{width}-{name}.png", animations="disabled")

    run = send("杭州西湖附近有哪些景点？明天适合散步吗？")
    expect(toggle).to_have_count(0)
    run.events.put(
        frame(
            2,
            "progress",
            {
                "messageId": run.mid,
                "conversationId": "999",
                "steps": [{"kind": "ORDERS", "state": "DONE"}],
            },
        )
    )
    run.events.put(
        frame(
            3,
            "progress",
            {
                "messageId": run.mid,
                "conversationId": run.cid,
                "steps": [{"kind": "internal-secret", "state": "DONE"}],
            },
        )
    )
    place = ("ATTRACTIONS", "DONE")
    weather = ("WEATHER", "RUNNING")
    run.progress(4, place, place, weather)
    expect(toggle).to_have_attribute("aria-expanded", "true")
    expect(history.locator("li")).to_have_text(["已查询景点 2 次", "正在查询天气…"])
    shot("running")
    toggle.click()
    expect(history).to_be_hidden()
    expect(toggle).to_contain_text("正在查询天气")
    toggle.press("Enter")
    expect(history).to_be_visible()
    page.locator(".close-btn" if widget else ".advisor-drawer .el-drawer__close-btn").click()
    expect(field).to_be_hidden()
    entry.click()
    expect(history).to_be_visible()
    run.progress(5, place, place, ("WEATHER", "DONE"))
    run.text(6, "建议从**断桥**出发，沿白堤慢慢走到孤山。")
    expect(body).to_contain_text("沿白堤")
    expect(history).to_contain_text("正在生成回复")
    run.end(7)
    expect(toggle).to_have_attribute("aria-expanded", "false")
    expect(toggle).to_have_text("已处理")
    expect(stop).to_have_count(0)
    shot("collapsed")
    toggle.click()
    expect(history.locator("li")).to_have_text(["已查询景点 2 次", "已查询天气 1 次", "已生成回复"])
    expect(body).to_be_in_viewport(ratio=0.95)
    shot("expanded")
    run = send("明天去西湖步行，要带伞吗？")
    thinking = {"kind": "THINKING", "state": "RUNNING", "topics": []}
    run.progress(2, thinking)
    expect(toggle).to_have_text("处理过程")
    expect(history).to_be_visible()
    expect(history).to_contain_text("正在思考")
    expect(history.locator(".hemisphere")).to_have_count(2)
    expect(history.locator(".sweep")).not_to_have_css("animation-name", "none")
    expect(history.locator(".hemisphere").first).not_to_have_css("animation-name", "none")
    page.emulate_media(reduced_motion="reduce")
    expect(history.locator(".sweep")).to_have_css("animation-name", "none")
    expect(history.locator(".hemisphere").first).to_have_css("animation-name", "none")
    expect(history.locator(".sweep")).not_to_have_css("color", "rgba(0, 0, 0, 0)")
    page.emulate_media(reduced_motion="no-preference")
    shot("single")
    if widget:
        expect(body).to_be_empty()
    else:
        expect(body).to_have_count(0)
    first = {**thinking, "topics": ["WEATHER"], "summary": "湖边遮挡少，"}
    run.progress(3, first)
    expect(toggle).to_be_enabled()
    summaries = history.locator(".summary")
    rounds = history.locator(".round-toggle")
    expect(summaries.first).to_have_text(first["summary"])
    expect(history.locator(".thinking")).not_to_contain_text("天气情况")
    rounds.first.click()
    expect(rounds.first).to_contain_text("正在思考")
    first = {**first, "state": "DONE", "elapsedMs": 1360, "summary": "湖边遮挡少，带伞要考虑风雨。"}
    run.progress(4, first, weather)
    expect(history).to_contain_text("正在查询天气")
    expect(summaries.first).to_be_hidden()
    checked = {"kind": "WEATHER", "state": "DONE", "elapsedMs": 143,
               "detail": {"subject": "杭州", "items": ["4月1日 小雨 12～19℃", "4月2日 多云 13～20℃"]}}
    second = {**thinking, "topics": ["TRANSIT", "WEATHER", "PACKING"], "summary": "如果风力较大，"}
    run.progress(5, first, checked, second)
    tools = history.locator(".tool-toggle")
    expect(tools).to_have_text("已查询杭州天气")
    expect(history.locator(".result")).to_have_text(checked["detail"]["items"])
    expect(history.locator(":scope > li > .step-toggle")).to_have_count(3)
    tools.press("Enter")
    expect(history.locator(".results")).to_be_hidden()
    expect(summaries.last).to_have_text(second["summary"])
    expect(summaries.last).to_be_visible()
    rounds.last.press("Enter")
    second = {**second, "summary": second["summary"] + "轻便雨衣更适合沿湖步行。"}
    run.progress(6, first, checked, second)
    expect(summaries.last).to_have_text(second["summary"])
    expect(summaries.last).to_be_hidden()
    rounds.last.click()
    expect(summaries.last).to_be_visible()
    expect(history.locator(".live.thinking")).to_have_text("正在思考" + second["summary"])
    expect(history.locator(".thinking [aria-label='思考主题'], .thinking .result-chip")).to_have_count(0)
    expect(history.locator(".sweep")).to_have_count(1)
    expect(history.locator(".hemisphere")).to_have_count(2)
    shot("thinking")
    run.events.put(None)
    expect(history).to_contain_text("正在重新连接")
    expect(progress.locator(".sweep, .moving")).to_have_count(0)
    run.progress(6, first, checked, second)
    second = {**second, "summary": second["summary"] + "若是零星小雨，折叠伞更方便收纳。"}
    run.progress(7, first, checked, {**second, "state": "DONE", "elapsedMs": 2450})
    run.text(8, "建议随身带一把折叠伞。")
    run.end(9)
    expect(toggle).to_have_text("已处理")
    expect(toggle).to_have_attribute("title", "思考 2 次，共 3.81 秒")
    expect(progress.locator(".sweep, .moving")).to_have_count(0)
    expect(summaries.last).to_be_visible()
    expect(body).to_have_text("建议随身带一把折叠伞。")
    expect(history).to_be_hidden()
    assert server.replays[-1] == (run.mid, "6")
    expect(body).to_have_text("建议随身带一把折叠伞。")
    toggle.click()
    expect(history.locator("li.thinking")).to_have_count(2)
    expect(history).to_contain_text("已完成思考 · 1.36 秒")
    expect(history).to_contain_text("已完成思考 · 2.45 秒")
    expect(history).to_contain_text("已查询杭州天气")
    expect(history.locator(".results")).to_be_hidden()
    expect(rounds).to_have_count(2)
    expect(summaries.first).to_be_hidden()
    expect(summaries.last).to_be_visible()
    rounds.first.click()
    tools.click()
    expect(history.locator(".results")).to_be_visible()
    expect(summaries.first).to_be_visible()
    expect(summaries.last).to_be_visible()
    expect(summaries).to_have_text([first["summary"], second["summary"]])
    rounds.last.press("Space")
    expect(history.locator(".results")).to_be_visible()
    expect(summaries.first).to_be_visible()
    expect(summaries.last).to_be_hidden()
    shot("thought")
    run = send("杭州有哪些景点和酒店？")
    sights = {"kind": "ATTRACTIONS", "state": "DONE", "elapsedMs": 53, "detail": {
        "subject": "杭州", "items": ["西湖", "灵隐寺", "西溪湿地", "雷峰塔", "河坊街", "太子湾公园"]}}
    hotel = {"kind": "HOTELS", "state": "DONE", "elapsedMs": 24,
             "detail": {"subject": "杭州", "items": ["湖畔酒店", "湖滨客栈"]}}
    run.progress(2, sights, hotel)
    expect(tools).to_have_text(["已查询杭州景点", "已查询杭州酒店"])
    expect(history.locator(".result")).to_have_count(6)
    history.locator(".more").click()
    expect(history.locator(".result")).to_have_count(8)
    tools.first.press("Space")
    expect(history.locator(".results").first).to_be_hidden()
    expect(history.locator(".results").last).to_be_visible()
    tools.first.click()
    expect(history.locator(".result").nth(5)).to_be_visible()
    shot("tools")
    run.text(3, "可以住在湖滨一带。")
    run.end(4)
    expect(toggle).to_have_text("已处理")
    assert not errors, errors
    if widget:
        context.close()
        return

    def fresh():
        page.get_by_role("button", name="新建对话").click()
        expect(last).to_have_count(0)

    page.reload(wait_until="networkidle")
    entry.click()
    expect(toggle).to_have_text("已处理")
    toggle.click()
    expect(history.locator(".result").first).to_have_text("西湖")
    earlier = page.locator(".message-row.ai").filter(has_text="建议随身带一把折叠伞")
    expect(earlier.locator(".progress-toggle")).to_have_attribute("title", "思考 2 次，共 3.81 秒")
    earlier.locator(".progress-toggle").click()
    expect(earlier.locator(".result")).to_have_text(checked["detail"]["items"])
    expect(earlier.locator("li.thinking")).to_have_count(2)
    expect(earlier.locator(".summary").last).to_be_hidden()
    earlier.locator(".round-toggle").last.click()
    expect(earlier.locator(".summary").last).to_be_visible()
    expect(earlier.locator(".summary").last).to_have_text(second["summary"])
    expect(earlier.locator(".thinking").last).to_have_text("已完成思考 · 2.45 秒" + second["summary"])
    fresh()
    run = send("和父母沿湖步行半小时，哪里可以坐下来？")
    long_note = "沿湖步行要给休息留出时间，尽量选择平坦、随时可以折返的路段。" * 4 + "<b>近一些</b>"
    long_step = {**thinking, "summary": long_note}
    last.evaluate("""el => {
        el.briefs = []
        const observer = new MutationObserver(() => {
            const text = el.querySelector('.summary')?.textContent
            if (text && text !== el.briefs.at(-1)) el.briefs.push(text)
        })
        observer.observe(el, { subtree: true, childList: true, characterData: true })
    }""")
    run.progress(2, long_step)
    expect(summaries.first).to_be_visible()
    expect(summaries.first).to_have_text(long_note)
    chunks = last.evaluate("el => el.briefs")
    assert len(chunks) > 1 and all(long_note.startswith(text) for text in chunks)
    expect(summaries.first.locator("b")).to_have_count(0)
    if width < 400:
        assert summaries.first.evaluate("el => el.scrollHeight > el.clientHeight && el.scrollWidth <= el.clientWidth")
    run.progress(3, {**long_step, "state": "DONE", "elapsedMs": 930})
    run.text(4, "可以在湖边找长椅。")
    run.end(5)
    expect(body).to_have_text("可以在湖边找长椅。")
    expect(summaries.first).to_be_visible()
    rounds.first.click()
    expect(summaries.first).to_be_hidden()
    rounds.first.click()
    expect(summaries.first).to_be_visible()
    page.wait_for_timeout(1900)
    expect(summaries.first).to_be_visible()
    fresh()
    run = send("如何安排步行路线？")
    run.progress(2, {**thinking, "topics": ["ROUTE"]})
    expect(history.locator(".thinking")).to_have_text("正在思考")
    expect(rounds).to_have_count(0)
    stop.click()
    run.end(3, "cancelled")
    expect(toggle).to_have_text("已取消")
    expect(progress.locator(".sweep, .moving")).to_have_count(0)
    toggle.click()
    expect(history).to_contain_text("思考 · 已取消")
    expect(history).not_to_contain_text("已生成回复")
    fresh()
    run = send("春游需要带什么？")
    run.progress(2, {**thinking, "topics": ["PACKING"]})
    expect(history.locator(".thinking")).to_have_text("正在思考")
    run.progress(3, {**thinking, "topics": ["PACKING"], "state": "DONE", "elapsedMs": 327})
    run.text(4, "带上水和轻便的外套。")
    run.end(5)
    expect(toggle).to_have_text("已处理")
    expect(toggle).to_have_attribute("title", "思考 1 次，共 327 毫秒")
    expect(history).to_be_hidden()
    expect(body).to_have_text("带上水和轻便的外套。")
    toggle.click()
    expect(history.locator(".thinking")).to_have_text("已完成思考 · 327 毫秒")
    expect(rounds).to_have_count(0)
    expect(history).to_contain_text("已生成回复")
    fresh()
    run = send("查资料 杭州云舟馆建筑特色")
    run.progress(2, ("KNOWLEDGE", "RUNNING"))
    expect(history).to_contain_text("正在搜索资料")
    expect(history.locator(".meridian")).not_to_have_css("animation-name", "none")
    shot("search")
    run.progress(3, {"kind": "KNOWLEDGE", "state": "DONE", "elapsedMs": 32,
                     "detail": {"subject": "云舟馆建筑特色", "items": ["合成展馆导览第六页"]}})
    run.text(4, "展厅以船形木梁连接两座内院。")
    expect(body).to_contain_text("木梁")
    run.events.put(None)
    expect(history).to_contain_text("正在重新连接")
    run.events.put(frame(4, "delta", "展厅以船形木梁连接两座内院。"))
    run.text(5, "\n\n资料来源　合成展馆导览第六页（编号 6）")
    run.end(6)
    expect(toggle).to_have_text("已处理")
    assert server.replays[-1] == (run.mid, "4")
    assert body.inner_text().count("木梁") == 1
    expect(body).to_contain_text("编号 6")
    toggle.click()
    expect(history).to_contain_text("已搜索云舟馆建筑特色资料")
    expect(history.locator(".result")).to_have_text("合成展馆导览第六页")
    shot("source")
    page.reload(wait_until="networkidle")
    entry.click()
    expect(toggle).to_have_attribute("aria-expanded", "false")
    toggle.click()
    expect(history.locator(".result")).to_have_text("合成展馆导览第六页")
    expect(body).to_contain_text("编号 6")
    page.get_by_role("button", name="历史对话").click()
    page.locator(".open-session", has_text="旧版对话").click()
    expect(body).to_have_text("旧版回答仍可阅读")
    expect(toggle).to_have_count(0)
    fresh()
    run = send("请给我一句旅行建议")
    run.text(2, "留一点时间给路上的风景。")
    run.end(3)
    expect(last).to_contain_text("已完成")
    expect(last.locator(".reply-progress")).to_have_count(0)
    fresh()
    run = send("查询附近酒店")
    run.progress(2, ("HOTELS", "RUNNING"))
    expect(history).to_contain_text("正在查询酒店")
    run.text(3, "先看看湖滨一带。")
    expect(body).to_contain_text("湖滨")
    run.events.put(None)
    # An active fetch stream keeps the page busy until cancellation.
    with page.expect_request(origin + CHAT + "/stream/" + run.mid):
        page.reload(wait_until="domcontentloaded")
    expect(history).to_contain_text("正在查询酒店")
    assert server.replays[-1] == (run.mid, "3")
    run.events.put(frame(3, "delta", "先看看湖滨一带。"))
    with page.expect_response(lambda res: res.request.method == "DELETE"):
        stop.click()
    assert server.stops[-1] == CHAT + "/stream/" + run.mid
    expect(last).to_contain_text("正在停止")
    run.end(4, "cancelled")
    expect(toggle).to_have_text("已取消")
    toggle.click()
    expect(history).to_contain_text("查询酒店 · 已取消")
    expect(body).to_have_text("先看看湖滨一带。")
    shot("cancelled")
    fresh()
    run = send("查询天气和景点")
    run.progress(2, place, weather)
    run.text(3, "西湖附近可以步行游览。")
    run.end(4, "failed")
    expect(toggle).to_have_text("生成失败")
    toggle.click()
    expect(history).to_contain_text("查询天气 · 已中断")
    expect(last).not_to_contain_text("internal-secret")
    expect(stop).to_have_count(0)
    shot("failed")
    fresh()
    run = send("请查酒店报价")
    run.progress(2, ("QUOTE", "RUNNING"))
    draft = {
        "draftId": "draft-1",
        "hotelId": "42",
        "roomTypeId": "11",
        "roomType": "湖景双床房",
        "checkIn": "2030-04-01",
        "checkOut": "2030-04-02",
        "roomCount": 1,
        "totalPrice": 600,
        "expiresAt": 4102444800000,
    }
    run.events.put(frame(3, "bookingDraft", draft))
    run.events.put(frame(4, "bookingDraft", draft))
    run.progress(5, ("QUOTE", "DONE"))
    run.text(6, "请核对报价，确认后才会创建订单。")
    run.end(7)
    expect(toggle).to_have_text("已处理")
    expect(last.get_by_role("button", name="确认预订")).to_have_count(1)
    shot("quote")
    assert not server.unexpected, server.unexpected
    fresh()
    run = send("请列出每天的游览建议")
    run.text(2, "\n\n".join(f"### 第 {day} 天\n\n上午沿湖慢走，下午留出休息时间。" for day in range(1, 16)))
    run.end(3)
    expect(body).to_contain_text("第 15 天")
    scroller = page.locator(".chat-body")
    for expanded in ([False, True] if width > 760 else [False]):
        if expanded:
            page.get_by_role("button", name="全屏对话").click()
            expect(page.locator(".advisor-drawer")).to_have_css("width", f"{width}px")
        assert scroller.evaluate("""el => {
            const bounds = selector => el.closest('.advisor-drawer').querySelector(selector).getBoundingClientRect()
            const drawer = el.closest('.advisor-drawer').getBoundingClientRect()
            const footer = bounds('.chat-footer')
            return el.scrollHeight > el.clientHeight && el.scrollWidth === el.clientWidth
                && Math.abs(el.getBoundingClientRect().right - drawer.right) < 1
                && Math.abs(bounds('.chat-thread').left - footer.left) < 1
                && Math.abs(footer.left + footer.right - drawer.left - drawer.right) < 1
                && footer.width < 960
        }""")
        scroller.evaluate("el => el.scrollTop = 0")
        page.get_by_role("button", name="回到最新消息").click()
        expect(page.locator(".chat-latest")).to_be_hidden()
        if expanded:
            page.get_by_role("button", name="退出全屏").click()
    fresh()
    run = send("帮我查订单")
    run.progress(2, ("ORDERS", "RUNNING"))
    expect(history).to_contain_text("查询订单")
    second = context.new_page()
    second.goto(origin + "/")
    second.evaluate("""() => {
        localStorage.userInfo = JSON.stringify({info:{id:'18',username:'旅客乙'}})
        localStorage.token = JSON.stringify({accessToken:'second',refreshToken:'fake'})
    }""")
    expect(page.locator(".user-name")).to_have_text("旅客乙")
    run.end(3)
    entry.click()
    expect(last).to_have_count(0)
    expect(page.locator(".chat-main")).not_to_contain_text("订单")
    assert len(server.runs) == 13
    assert not errors and not server.unexpected, (errors, server.unexpected)
    context.close()


if __name__ == "__main__":
    assert (DIST / "index.html").is_file()
    OUT.mkdir(exist_ok=True, parents=True)
    with ThreadingHTTPServer(("127.0.0.1", 0), Local) as server, sync_playwright() as pw:
        threading.Thread(target=server.serve_forever, daemon=True).start()
        browser = pw.chromium.launch(channel="chrome", headless=True, args=["--no-proxy-server"])
        try:
            for width in (1440, 390):
                for widget in (False, True):
                    server.runs, server.replays, server.stops, server.unexpected = {}, [], [], []
                    check(browser, server, width, widget)
                    print(
                        width,
                        "widget" if widget else "guide",
                        "passed",
                        len(server.runs),
                        "posts",
                        server.replays,
                        flush=True,
                    )
        finally:
            browser.close()
            server.shutdown()
