"""Run against local Vite with Python Playwright and Chrome. All business traffic is intercepted."""

import datetime as dt
import json
import os
import pathlib
from urllib.parse import urlparse

from playwright.sync_api import expect, sync_playwright

fixture = pathlib.Path("../chufala-backend/chufala-web/src/test/resources/m0/plan.sse").read_text(
    encoding="utf8"
)
trip = json.loads(fixture.split("event:complete\ndata:")[1].splitlines()[0])
history = [dict(trip, id=trip["planId"], createTime="2030-02-01", preferences=["自然风光"])]
history.append(
    {
        "id": "4567",
        "destination": "杭州",
        "startDate": "2030-04-05",
        "dayNum": 1,
        "people": 2,
        "budget": 3000,
        "createTime": "2030-02-01",
    }
)
history.append(
    {
        "id": "1234",
        "createTime": "2030-02-01",
        "destination": "大理",
        "startDate": "2030-04-01",
        "dayNum": 1,
        "people": 1,
        "budget": 1000,
    }
)
url = "http://127.0.0.1:" + os.getenv("GUIDE_PORT", "18911")


def summary(changed):
    return {
        "stops": [
            {
                "id": "22" if changed else "13",
                "name": "丝绸博物馆" if changed else "茶园",
                "start": "09:00",
                "end": "10:00",
                "restMinutes": 0,
                "price": None,
            }
        ],
        "hotels": ["茶山小院"],
        "total": 870,
        "missing": ["餐饮费用"],
    }


def scheduled(version=1, changed=False):
    data = json.loads(json.dumps(trip))
    data.update(
        version=version,
        planning={
            "workflow": "python-v2",
            "constraints": {"pace": "标准", "avoid": [], "mustVisit": []},
            "notes": [],
            "ranges": [],
        },
    )
    for day in data["dailySchedules"]:
        day["weatherAttributions"] = ["示例气象站", "https://example.test/forecast"]
        for i, stop in enumerate(day["activities"]):
            stop["visit"] = {
                "start": "09:00" if not i else "14:00",
                "end": "10:00" if not i else "15:00",
                "minutes": 60,
                "source": "默认估算",
                "restMinutes": 10,
            }
    data["dailySchedules"][-1]["weatherAttributions"].append("第三天补充说明")
    data["dailySchedules"][1]["weather"] = "薄雾"
    data["dailySchedules"][1]["activities"][0].update(summary(changed)["stops"][0])
    return data


def handle(route):
    req = route.request
    u = urlparse(req.url)
    if u.path == "/screenshot":
        assert "id=" + trip["planId"] in u.query
        return route.fulfill(
            headers={"Access-Control-Allow-Origin": url},
            content_type="image/png" if state.get("image") else "text/html",
            body=state.get("image", "not ready"),
        )
    if u.netloc != urlparse(url).netloc:
        return route.abort()
    if not u.path.startswith("/api/"):
        return route.continue_()
    path = u.path[4:]
    requests.append((req.method, path))
    data = {
        "/agent/plan/history": history,
        "/agent/plan/" + trip["planId"]: state["detail"],
        "/user/info": {"id": "100", "vip": state["vip"], "nickname": "游客"},
    }.get(path, [])
    if path == "/agent/plan/" + trip["planId"] and state.pop("unavailable", False):
        return route.fulfill(status=503, json={})
    if path == "/agent/plan/4567":
        data = dict(
            trip,
            planId="4567",
            dayNum=1,
            dailySchedules=[{"day": 1, "activities": [{"id": "98", "name": "音乐厅"}]}],
        )
    if path == "/agent/plan/1234":
        data = state["detail"]
    if path.endswith("/weather") and state.get("rain"):
        data = [
            {
                "day": 1,
                "weather": "小雨",
                "weatherDate": "2030-04-01",
                "temperature": "10～15℃",
                "weatherSource": "本地样例",
                "weatherQueriedAt": "2030-04-01T01:00:00Z",
            }
        ]
    if path.endswith("/options"):
        data = [{"id": "99", "name": "美术馆", "minutes": 45}]
    if "/edits/" in path:
        body = req.post_data_json
        assert body["days"][0][0] == {"id": "12", "minutes": 90}
        assert body["days"][0][2] == {"id": "99", "minutes": 45}
        plan = scheduled(4, True)
        first = plan["dailySchedules"][0]["activities"]
        first.reverse()
        first[0]["visit"].update(minutes=90)
        first.append({"id": "99", "name": "美术馆", "visit": first[1]["visit"]})
        data = {"plan": plan, "requestId": "change", "fingerprint": "preview"}
        if path.endswith("/confirm"):
            assert body["confirmed"] and body["fingerprint"] == "preview"
            state["detail"] = data = dict(plan, version=5)
    if "/versions/" in path:
        data = scheduled(int(path.split("/")[-1]))
    if "/proposals/" in path:
        action = path.split("/")[-1]
        state["decisions"].append((action, req.post_data_json))
        if state.pop("conflict", False):
            return route.fulfill(status=409, json={})
        if state.pop("lost", False):
            return route.fulfill(status=503, json={})
        version = req.post_data_json["baseVersion"] + 1
        data = {"status": {"confirm": "APPLIED", "undo": "UNDONE", "reject": "REJECTED"}[action]}
        if action != "reject":
            state["detail"] = scheduled(version, action == "confirm")
            data.update(version=version, plan=state["detail"])
    if path == "/agent/chat/history" and state.pop("history_unavailable", False):
        return route.fulfill(status=503, json={})
    if path == "/agent/chat/history":
        data = state.get("conversations", [])
    if path == "/agent/chat/901" and req.method == "GET":
        data = [{"id": "101", "role": "user", "content": "西湖旁的酒店", "createTime": "2030-01-01T10:15:00"}]
    if path == "/agent/chat/902" and req.method == "GET":
        state["pending_session"] = route
        return
    if path == "/agent/chat/902" and req.method == "DELETE" and state.pop("delete_error", False):
        return route.fulfill(status=503, json={})
    if path == "/agent/chat/stream/89":
        # Hold the continuation until the reader has scrolled up.
        state["resume"] = route
        return
    if path == "/agent/chat-image":
        data = ["155"]
    if path == "/agent/chat":
        state["chat"] = req.post_data_json
        if state.pop("long_reply", False):
            days = [
                f"### 第 {i} 天\n\n上午沿白堤散步，经过平湖秋月再到孤山。中午在附近吃饭，下午留出一小时休息。"
                for i in range(1, 10)
            ]
            text = "\n\n".join(days) + "\n\n" + "hangzhou" * 24
            return route.fulfill(
                content_type="text/event-stream",
                headers={"X-Conversation-Id": "88", "X-Message-Id": "89"},
                body="id:1\nevent:delta\ndata:" + json.dumps(text) + "\n\n",
            )
        if state.pop("membership_expired", False):
            return route.fulfill(status=403, body="")
        event = ""
        if state["chat"].get("fileIds"):
            event = "event:delta\ndata:去杭州三天，预算五千，喜欢美食。\n\n"
        if "只换上午" in state["chat"]["message"]:
            if "13" in state["chat"]["lockedIds"]:
                event = "event:delta\ndata:茶园已锁定\n\n"
            elif state.pop("no_option", False):
                event = "event:delta\ndata:没有合适的室内候选\n\n"
            else:
                card = {
                    "planId": trip["planId"],
                    "proposalId": "00000000-0000-4000-8000-000000000017",
                    "baseVersion": state["chat"]["baseVersion"],
                    "status": "PENDING",
                    "diff": {"day": 2, "before": summary(False), "after": summary(True)},
                }
                event = "event:tripProposal\ndata:" + json.dumps(card) + "\n\n"
        return route.fulfill(
            content_type="text/event-stream",
            headers={"X-Conversation-Id": "42", "X-Message-Id": "43"},
            body=event + "event:delta\ndata:请带伞\n\nevent:complete\ndata:ok\n\n",
        )
    if path == "/agent/plan" and req.method == "POST":
        state["submitted"] = req.post_data_json
        data = "plan-1"
    if path == "/agent/progress/plan-1":
        state["cursor"] = req.headers.get("last-event-id")
        if state["stream"] == "drop":
            return route.fulfill(
                content_type="text/event-stream",
                body='id:7\nevent:progress\ndata:{"node":"fetchCandidate"}\n\n',
            )
        if state["stream"] == "expired":
            return route.fulfill(status=404, body="")
        if state["stream"] == "failed":
            return route.fulfill(
                content_type="text/event-stream", body="event:failed\ndata:没有符合条件的候选\n\n"
            )
        return route.fulfill(content_type="text/event-stream", body=fixture)
    if path == "/agent/plan/plan-1" and req.method == "DELETE":
        data = None
    if path == "/agent/plan/task/plan-1":
        data = trip
    route.fulfill(json={"code": 0, "data": data})


def shot(name):
    if os.getenv("GUIDE_SHOTS"):
        page.screenshot(path=pathlib.Path(os.environ["GUIDE_SHOTS"]) / f"{name}-{w}.png")


def check_size():
    assert page.evaluate("document.documentElement.scrollWidth <= innerWidth"), w


def close_drawer():
    page.keyboard.press("Escape")
    L(".el-drawer:visible").first.wait_for(state="hidden")


def test_model_picker():
    click("旅行顾问")
    if w == 1440:
        click("历史对话")
        expect(L(".sessions")).to_contain_text("历史对话加载失败")
        L(".sessions").get_by_role("button", name="重试").click()
        expect(L(".sessions")).to_contain_text("暂无对话")
        click("返回对话")
    trigger = L(".model-picker .trigger")
    deepseek = L(".model-picker .option").filter(has_text="DeepSeek")
    field = page.get_by_role("textbox", name="旅行问题")
    expect(trigger).to_have_text("Qwen")
    field.fill("比较两条杭州路线")
    trigger.click()
    expect(deepseek).to_be_in_viewport()
    shot("model-picker")
    page.keyboard.press("Escape")
    expect(trigger).to_be_focused()
    expect(field).to_have_value("比较两条杭州路线")
    trigger.click()
    if state["vip"]:
        page.keyboard.press("ArrowDown")
        expect(deepseek).to_be_focused()
        page.keyboard.press("Enter")
        expect(trigger).to_have_text("DeepSeek")
    else:
        expect(deepseek).to_be_disabled()
        expect(L(".model-picker a")).to_have_attribute("href", "/my/subscription")
        field.click()
        expect(deepseek).not_to_be_visible()
    assert ("POST", "/agent/chat") not in requests
    field.press("Enter")
    expect(L(".chat-body")).to_contain_text("请带伞")
    assert state["chat"]["model"] == ("deepseek" if state["vip"] else "qwen")
    assert state["chat"]["message"] == "比较两条杭州路线"
    if state["vip"]:
        state["membership_expired"] = True
        field.fill("预算能否再低些")
        click("发送")
        expect(L(".chat-body")).to_contain_text("已切回 Qwen")
        expect(field).to_have_value("预算能否再低些")
        expect(trigger).to_have_text("Qwen")
        assert requests.count(("POST", "/agent/chat")) == 2
        assert state["chat"]["conversationId"] == "42"
    click("新建对话")
    close_drawer()


def test_chat_reading():
    click("旅行顾问")
    drawer = L(".advisor-drawer")
    field = page.get_by_role("textbox", name="旅行问题")
    body = L(".chat-body")
    latest = page.get_by_role("button", name="回到最新消息")
    field.fill("杭州有哪些适合散步的路线？")
    field.press("Shift+Enter")
    field.press_sequentially("Day 1")
    draft = "杭州有哪些适合散步的路线？\nDay 1"
    expect(field).to_have_value(draft)
    assert 45 <= field.bounding_box()["height"] <= 105
    if w == 1440:
        assert 800 <= drawer.bounding_box()["width"] <= 920
        click("全屏对话")
        expect(drawer).to_have_css("width", f"{w}px")
        expect(field).to_have_value(draft)
        assert L(".chat-footer").bounding_box()["width"] < 960
        field.press("Escape")
        expect(L(".expand-chat")).to_have_accessible_name("全屏对话")
        expect(field).to_have_value(draft)
    else:
        expect(L(".expand-chat")).to_have_count(0)
    state["long_reply"] = True
    with page.expect_request("**/agent/chat/stream/89"):
        field.press("Enter")
    assert state["chat"]["message"] == draft
    expect(body).to_contain_text("第 9 天")
    expect(body).to_contain_text("生成中")
    expect(body.locator("h3")).to_have_count(9)
    assert body.evaluate("e => e.scrollTop > 100 && e.scrollHeight - e.clientHeight - e.scrollTop < 3")
    body.evaluate("e => e.scrollTop = 90")
    expect(latest).to_be_in_viewport()
    resume = state.pop("resume")
    assert resume.request.headers["last-event-id"] == "1"
    resume.fulfill(
        content_type="text/event-stream",
        body='id:2\nevent:delta\ndata:"\\n\\n行程结束"\n\nid:3\nevent:complete\ndata:ok\n\n',
    )
    expect(body).to_contain_text("已完成")
    expect(body).to_contain_text("行程结束")
    assert body.inner_text().count("第 1 天") == 1
    assert abs(body.evaluate("e => e.scrollTop") - 90) < 3
    if w == 1440:
        assert L(".markdown-body").bounding_box()["width"] >= 680
        assert body.bounding_box()["height"] >= 680
        click("历史对话")
        click("返回对话")
        assert abs(body.evaluate("e => e.scrollTop") - 90) < 3
    shot("reading")
    latest.click()
    expect(latest).not_to_be_visible()
    assert body.evaluate("e => e.scrollHeight - e.clientHeight - e.scrollTop < 3")
    assert body.evaluate("e => e.scrollWidth <= e.clientWidth")
    expect(L(".send-btn")).to_be_in_viewport()
    click("新建对话")
    close_drawer()


def test_chat_history():
    today = dt.date.today()
    state["conversations"] = [
        {"id": "901", "title": "推荐附近的酒店", "createTime": f"{today}T10:15:00"},
        {"id": "902", "title": "推荐附近的酒店", "createTime": f"{today}T09:20:00"},
        {"id": "903", "title": "张家界第3天几点出发？", "createTime": f"{today - dt.timedelta(days=1)}T08:30:00"},
        {"id": "904", "title": "Hangzhou" * 22, "createTime": f"{today - dt.timedelta(days=4)}T16:55:00"},
        {"id": "905", "title": "杭州有哪些景点", "createTime": f"{today - dt.timedelta(days=50)}T14:00:00"},
    ]
    page.reload(wait_until="networkidle", timeout=45000)
    state.pop("conversations")
    click("旅行顾问")
    click("历史对话")
    rows = L(".sessions .open-session")
    field = page.get_by_role("textbox", name="搜索对话标题")
    expect(rows).to_have_count(5)
    assert L(".sessions .day h3").all_text_contents()[:3] == ["今天", "昨天", "近 7 天"]
    assert L(".history-list").evaluate("e=>e.scrollWidth <= e.clientWidth")
    field.fill("无匹配标题")
    expect(L(".sessions")).to_contain_text("没有匹配的对话")
    click("查看全部对话")
    field.fill("  hangzhou  ")
    expect(rows).to_have_count(1)
    click("清空搜索")
    rows.first.click()
    expect(L(".chat-body")).to_contain_text("西湖旁的酒店")
    draft = page.get_by_role("textbox", name="旅行问题")
    draft.fill("住两晚")
    click("历史对话")
    expect(rows.first).to_have_attribute("aria-current", "true")
    expect(rows.first).to_contain_text("10:15")
    shot("chat-history")
    rows.first.click()
    expect(draft).to_have_value("住两晚")
    assert requests.count(("GET", "/agent/chat/901")) == 1

    click("历史对话")
    with page.expect_request("**/agent/chat/902"):
        rows.nth(1).click()
    click("返回对话")
    expect(draft).to_have_value("住两晚")
    state.pop("pending_session").fulfill(json={"code": 0, "data": []})
    click("历史对话")
    field.fill("酒店")
    expect(rows).to_have_count(2)
    remove = L(".sessions .remove").last
    remove.click()
    page.keyboard.press("Escape")
    expect(field).to_have_value("酒店")
    assert ("DELETE", "/agent/chat/902") not in requests
    state["delete_error"] = True
    remove.click()
    click("确认删除")
    expect(page.get_by_text("删除会话失败", exact=True)).to_be_visible()
    expect(rows).to_have_count(2)
    remove.click()
    click("确认删除")
    expect(rows).to_have_count(1)
    expect(rows.first).to_contain_text("当前")
    assert requests.count(("DELETE", "/agent/chat/902")) == 2
    click("返回对话")
    expect(draft).to_have_value("住两晚")
    click("新建对话")
    close_drawer()


def see_plan():
    expect(L(".result-banner")).to_contain_text("杭州")
    assert pos(".activity-item h3") < h
    check_size()


def check_weather_credits(root):
    credits = root.locator(".weather-credits")
    expect(credits).to_have_count(1)
    expect(credits).to_be_visible()
    expect(root.locator(".forecast .weather-credits, .day-weather .weather-credits")).to_have_count(0)
    assert credits.inner_text().count("高德地图 MCP") == 1
    assert credits.inner_text().count("示例气象站") == 1
    expect(credits).to_contain_text("第三天补充说明")
    expect(credits.locator("a")).to_have_attribute("href", "https://example.test/forecast")


def check_mist_icon(forecast):
    expect(forecast).to_contain_text("薄雾")
    icon = forecast.locator("img")
    expect(icon).to_have_attribute("src", "/weather/薄雾.png")
    expect(icon).to_be_visible()
    assert icon.evaluate("async img => { await img.decode(); return img.naturalWidth }") > 0


def test_budget():
    entry = page.get_by_role("button", name="查看费用明细", exact=True)
    expect(entry).to_be_visible()
    expect(entry).to_have_attribute("aria-expanded", "false")
    expect(entry).to_contain_text("未计入 餐饮费用")
    assert entry.evaluate("el => el.clientHeight >= 44 && el.scrollWidth <= el.clientWidth")
    if w == 1440:
        entry.press("Enter")
    elif w == 390:
        entry.get_by_text("¥870", exact=True).click()
    else:
        entry.get_by_text("查看费用明细", exact=True).click()
    expect(entry).to_have_attribute("aria-expanded", "true")
    panel = L(".budget-details")
    expect(panel.locator(".ratio")).to_contain_text("43.5%")
    expect(panel.locator(".missing")).to_contain_text("餐饮费用")
    expect(panel).not_to_contain_text("结余")
    expect(panel.locator(".plot svg")).to_be_visible()
    expect(panel.locator(".center")).to_contain_text("74.7%")
    shot("budget")
    panel.get_by_role("button", name="人均").click()
    expect(panel.locator(".item b")).to_have_text(["¥325", "¥60", "¥50"])
    panel.locator(".item").nth(1).click()
    expect(panel.locator(".center")).to_contain_text("门票")
    expect(panel.locator(".center")).to_contain_text("13.8%")
    panel.get_by_role("button", name="合计").click()
    expect(panel.locator(".item b")).to_have_text(["¥650", "¥120", "¥100"])
    panel.locator(".basis summary").click()
    expect(panel.locator(".basis p")).to_be_visible()
    assert panel.evaluate("el => el.scrollWidth <= el.clientWidth")
    close_drawer()
    expect(entry).to_have_attribute("aria-expanded", "false")
    if w == 1440:
        expect(entry).to_be_focused()


def test_export():
    click("导出图片")
    expect(L(".el-drawer:visible")).to_contain_text("当前第 4 版")
    click("生成图片")
    expect(page.get_by_text("暂时无法生成图片", exact=False)).to_be_visible()
    capture = page.context.new_page()
    capture.route("**/*", handle)
    capture.goto(url + "/share?id=" + trip["planId"] + "&capture=1")
    capture.wait_for_function("window.screenshotReady === true")
    card = capture.locator("#share-card")
    expect(card).to_contain_text("第 4 版")
    expect(card.locator(".budget-card .plot svg")).to_be_visible()
    expect(card.locator(".budget-card .units")).to_have_count(0)
    expect(card.locator(".budget-card .item b")).to_have_text(["¥650", "¥120", "¥100"])
    expect(card.locator(".budget-card .basis p")).to_be_visible()
    check_weather_credits(card)
    check_mist_icon(card.locator("#share-day-1 .day-weather"))
    state["image"] = card.screenshot()
    capture.close()
    with page.expect_download() as download:
        click("生成图片")
    file = download.value
    assert file.suggested_filename == "trip-" + trip["planId"] + ".png"
    assert file.path().read_bytes() == state["image"]
    close_drawer()


def test_proposals():
    state.update(detail=scheduled(), decisions=[])
    L(".history-btn").click()
    L(".history-item").first.click()
    expect(L(".result-banner")).to_contain_text("第 1 版")
    check_weather_credits(page)
    L(".day-nav nav button").nth(1).click()
    check_mist_icon(L("#itinerary-day-1 .forecast"))
    shot("mist")
    lock = L("#itinerary-day-1 input")
    lock.check()
    click("旅行顾问")
    preview = "预览第 2 天上午避雨方案"
    click(preview)
    expect(L(".chat-body")).to_contain_text("茶园已锁定")
    assert state["chat"]["lockedIds"] == ["13"]
    close_drawer()
    lock.uncheck()
    state["no_option"] = True
    click("旅行顾问")
    click(preview)
    expect(L(".chat-body")).to_contain_text("没有合适的室内候选")
    click(preview)
    expect(L(".proposal")).to_contain_text("丝绸博物馆")
    page.wait_for_timeout(180)
    assert L(".proposal").bounding_box()["width"] >= (w - 50 if w <= 390 else 400)
    shot("proposal")
    expect(L("#itinerary-day-1")).to_contain_text("茶园")
    click("保留原安排")
    expect(L(".proposal")).to_contain_text("已拒绝")
    click(preview)
    state["lost"] = True
    click("确认调整")
    click("重试确认调整")
    expect(L("#itinerary-day-1")).to_contain_text("丝绸博物馆")
    assert state["decisions"][1] == state["decisions"][2]
    click("撤销调整")
    expect(L(".result-banner")).to_contain_text("第 3 版")
    expect(L("#itinerary-day-1")).to_contain_text("茶园")
    click(preview)
    state.update(conflict=True, detail=scheduled(4, True))
    click("确认调整")
    click("打开最新行程")
    expect(L(".result-banner")).to_contain_text("第 4 版")
    expect(page.get_by_role("button", name=preview)).to_be_visible()
    close_drawer()
    expect(L("[aria-current=date]")).to_contain_text("第 2 天")
    click("行程对比")
    L(".el-drawer select").select_option("v1")
    expect(L(".columns")).to_contain_text("茶园")
    expect(L(".columns")).to_contain_text("丝绸博物馆")
    shot("compare")
    close_drawer()
    expect(L(".result-banner")).to_contain_text("第 4 版")
    if w >= 960:
        page.evaluate("""() => {
          window.AMap = {
            Map: class {
              constructor(el) { this.el = el }
              on(name, cb) { cb() }
              add(markers) { markers.forEach(m => this.el.append(m.el)) }
              setZoomAndCenter(z, p) { window.center = p }
              setFitView() {}
              destroy() { this.el.replaceChildren() }
            },
            Marker: class {
              constructor(config) { this.el = config.content }
              on(name, cb) { this.el.onclick = cb }
            }
          }
        }""")
        L(".day-nav nav button").first.click()
        click("地图")
        L(".guide-pin").last.click()
        expect(L("article.selected")).to_contain_text("南岸展馆")
        L(".activity-content h3").first.click()
        expect(L(".guide-pin.selected")).to_contain_text("湖畔步道")
        assert page.evaluate("window.center") == [120.15, 30.25]
        click("手册")
    if w == 1440:
        test_export()
    click("编辑路线")
    L(".route-days button").last.click()
    click("按日组合")
    L(".route-editor .choice").filter(has_text="2030-04-05").click()
    click("替换本日景点")
    expect(L(".editor .timeline")).to_contain_text("音乐厅")
    page.keyboard.press("Escape")
    click("退出编辑")
    L(".route-editor").wait_for(state="detached")
    click("编辑路线")
    click("咨询顾问")
    L(".route-editor .scope").first.get_by_text("上午", exact=True).click()
    L(".route-editor .scope").nth(1).get_by_text("全天", exact=True).click()
    L(".route-editor .veil").get_by_role("button", name="向顾问提问").click()
    field = page.get_by_role("textbox", name="旅行问题")
    prompt = field.input_value()
    expect(field).to_be_focused()
    assert "第1天湖畔步道" in prompt and "第2天丝绸博物馆" in prompt
    close_drawer()
    click("编辑路线")
    L(".route-days button").first.click()
    shot("editor")
    L(".editor .more").first.click()
    click("下移")
    L(".editor input[type=number]").first.fill("1.2")
    expect(page.get_by_role("button", name="复核整份行程")).to_be_disabled()
    expect(L(".editor")).to_contain_text("整数分钟")
    L(".editor input[type=number]").first.fill("90")
    click("添加景点")
    L(".route-editor .choice").filter(has_text="美术馆").click()
    click("复核整份行程")
    expect(L(".editor")).to_contain_text("核对新安排")
    expect(L(".result-banner")).to_contain_text("第 4 版")
    click("确认保存新版")
    expect(L(".result-banner")).to_contain_text("第 5 版")
    expect(L(".chapters")).to_contain_text("美术馆")
    state["rain"] = True
    click("刷新天气")
    expect(L(".weather-credits")).to_contain_text("本地样例")
    expect(L(".weather-credits")).to_contain_text("高德地图 MCP")
    expect(L(".weather-credits .source").first).to_contain_text("第 1 天")
    expect(L(".weather-credits .source").last).to_contain_text("第 2、3 天")
    L(".day-nav nav button").first.click()
    click("今日模式")
    expect(L(".daily")).to_contain_text("小雨")
    expect(L(".weather .weather-credits")).to_have_count(0)
    expect(L(".weather-credits")).to_contain_text("本地样例")
    expect(L(".weather-credits")).not_to_contain_text("高德地图 MCP")
    expect(L(".daily")).to_contain_text("原预报为")
    click("标记完成")
    expect(L(".daily h2")).to_contain_text("湖畔步道")
    click("撤回完成")
    L(".daily label input").uncheck()
    expect(L(".daily .notice")).to_have_count(0)
    L(".day-nav nav button").nth(1).click()
    expect(L(".daily h2")).to_contain_text("丝绸博物馆")
    check_mist_icon(L(".daily .weather"))
    expect(L(".weather-credits")).to_contain_text("高德地图 MCP")
    expect(L(".weather-credits")).not_to_contain_text("本地样例")
    check_size()
    assert 120 <= pos(".daily h2") < 380
    L(".journal-toast").first.wait_for(state="hidden")
    shot("today")
    click("返回手册")
    expect(L("[aria-current=date]")).to_contain_text("第 2 天")
    state["detail"] = dict(
        trip, planId="1234", destination="大理", dayNum=1, dailySchedules=[{"day": 1}]
    )
    L(".history-btn").click()
    L(".history-item").last.click()
    expect(L(".result-banner")).to_contain_text("大理")
    expect(L(".chapters")).to_contain_text("暂无景点安排")
    expect(L(".weather-credits")).to_have_count(0)
    click("旅行顾问")
    expect(L(".chat-main")).to_contain_text("大理")
    assert "茶园" not in L(".chat-main").inner_text()
    close_drawer()
    print("proposals, editing and today PASS", w, flush=True)


def test_guide():
    page.goto(url + "/guide", wait_until="networkidle", timeout=45000)
    expect(L(".generate-btn")).to_be_visible(timeout=15000)
    print("width", w, "submit", pos(".generate-btn"), flush=True)
    assert pos(".generate-btn") + 50 <= h
    check_size()
    shot("new")
    test_model_picker()
    test_chat_reading()
    test_chat_history()
    page.evaluate("""() => {
      window.voiceStarts = 0
      window.SpeechRecognition = class {
        static async available({langs, processLocally}) {
          return processLocally && langs[0] === 'zh-CN' && window.allowVoice ? 'available' : 'downloadable'
        }
        get processLocally() { return this.local }
        set processLocally(v) { this.local = v }
        start() {
          window.voiceStarts++
          if (!this.local || this.lang !== 'zh-CN') throw Error('must be local')
          if (window.voiceStarts === 1) this.onerror({error:'not-allowed'})
          else this.onresult({results:[[{transcript:'去杭州三天，预算五千，喜欢美食'}]]})
          this.onend()
        }
        abort() {}
      }
    }""")
    click("一句话规划")
    expect(page.get_by_text("本机中文听写")).to_have_count(0)
    close_drawer()
    page.evaluate("window.allowVoice = true")
    click("一句话规划")
    assert page.evaluate("window.voiceStarts") == 0
    click("本机中文听写")
    expect(L(".el-drawer:visible")).to_contain_text("请检查麦克风权限")
    click("本机中文听写")
    expect(L(".el-drawer textarea")).to_have_value("去杭州三天，预算五千，喜欢美食")
    L(".el-drawer input[type=file]:visible").set_input_files(
        {
            "name": "guide.md",
            "mimeType": "text/markdown",
            "buffer": "去杭州三天，预算五千，喜欢美食".encode(),
        }
    )
    shot("brief")
    click("用顾问识别图片")
    L(".chat-uploader input[type=file]").set_input_files("public/weather/晴天.png")
    expect(L(".model-picker")).to_contain_text("豆包识图")
    expect(L(".preview-item .loading-mask")).to_have_count(0)
    click("发送")
    expect(L(".model-picker .trigger")).to_have_text("Qwen")
    click("提取旅行需求")
    assert state["chat"]["fileIds"] == ["155"]
    click("填入表单并核对")
    expect(L(".destination input")).to_have_value("杭州")
    expect(L(".notice")).to_contain_text("出发日期")
    state["unavailable"] = True
    L(".history-btn").click()
    expect(L(".history-item").first).to_be_visible()
    shot("history")
    L(".history-item").first.click()
    click("重新加载")
    see_plan()
    L(".el-message").first.wait_for(state="hidden")
    shot("guide")
    expect(L(".weather-credits")).to_have_count(1)
    expect(L(".forecast").first).to_contain_text("12～21℃")
    expect(L(".forecast").first).not_to_contain_text("高德地图 MCP")
    print("overview", pos(".result-banner"), "first", pos(".activity-item"), flush=True)
    if w > 960:
        L(".route-index button").last.click()
        expect(L("[aria-current=date]")).to_contain_text("第 1 天")
        assert 110 < pos("#stop-0-1") < 180
        page.evaluate("window.scrollTo({top:0,behavior:'instant'})")
    click("修改需求")
    L(".destination input").fill("大理")
    click("返回原行程")
    see_plan()
    assert not any(m == "POST" and path == "/agent/plan" for m, path in requests)
    L(".day-nav nav button").nth(1).click()
    expect(L("[aria-current=date]")).to_contain_text("第 2 天")
    y = page.evaluate("scrollY")
    assert pos(".day-nav") == 64
    click("旅行顾问")
    expect(L(".chat-main")).to_contain_text("杭州 · 第 2 天")
    shot("advisor")
    assert "张家界" not in L(".chat-main").inner_text()
    L(".quick-actions button").filter(has_text="上午下雨怎么办").click()
    expect(L(".message-row.ai:visible").last).to_contain_text("请带伞")
    assert state["chat"]["planId"] == trip["planId"] and "第2天" in state["chat"]["message"]
    L(".reference button").first.click()
    L(".el-drawer:visible").first.wait_for(state="hidden")
    assert abs(page.evaluate("scrollY") - y) < 3
    click("旅行顾问")
    click("取消引用")
    expect(L(".chat-main")).to_contain_text("按我的偏好推荐景点")
    close_drawer()
    L(".day-nav nav button").first.click()
    click("地图")
    expect(L(".route-map")).to_contain_text("地图暂不可用")
    L(".point").last.click()
    expect(L(".selected")).to_contain_text("南岸展馆")
    page.evaluate("window.scrollTo({top:0,behavior:'instant'})")
    click("刷新天气")
    expect(page.get_by_text("暂未查到行程日期的预报", exact=False)).to_be_visible()
    test_budget()
    click("修改需求")
    L(".constraints summary").click()
    L(".must").fill("西湖")
    L(".avoid").fill("西湖")
    L(".constraints summary").click()
    L(".generate-btn").click()
    expect(L(".must")).to_be_focused()
    L(".avoid").fill("")
    L(".generate-btn").click()
    expect(L(".loading-state")).to_contain_text("没有符合条件的候选")
    assert state["submitted"]["destination"] == "杭州"
    shot("failed")
    state["stream"] = "drop"
    click("重新生成行程")
    expect(L(".loading-state")).to_contain_text("正在恢复进度连接")
    shot("recovering")
    click("取消规划")
    expect(L(".loading-state")).to_contain_text("已取消规划")
    state["stream"] = "ok"
    click("重新生成行程")
    see_plan()
    state["stream"] = "drop"
    click("修改需求")
    L(".generate-btn").click()
    expect(L(".loading-state")).to_contain_text("正在恢复进度连接")
    state["stream"] = "expired"
    page.reload(wait_until="networkidle", timeout=45000)
    see_plan()
    assert state["cursor"] == "7"
    assert requests.count(("DELETE", "/agent/plan/plan-1")) == 1
    assert requests.count(("POST", "/agent/plan")) == 4
    assert ("GET", "/agent/plan/task/plan-1") in requests
    state["detail"] = dict(
        trip,
        dayNum=14,
        dailySchedules=[
            {"day": i, "activities": [{"id": str(i), "name": "站点" + str(i)}]} for i in range(1, 15)
        ],
    )
    L(".history-btn").click()
    L(".history-item").first.click()
    expect(L(".day-nav nav button")).to_have_count(14)
    L(".day-nav nav button").last.click()
    expect(L("[aria-current=date]")).to_contain_text("第 14 天")
    check_size()
    page.evaluate("window.scrollTo({top:0,behavior:'instant'})")
    expect(L("[aria-current=date]")).to_contain_text("第 1 天")
    state["detail"] = dict(trip, dayNum=1, dailySchedules=[], checkOut=trip["startDate"])
    L(".history-btn").click()
    L(".history-item").first.click()
    expect(L(".el-empty")).to_contain_text("暂无每日安排")
    click("修改需求")
    expect(L(".stay summary")).to_contain_text("0 晚")
    test_proposals()
    state["stream"] = "drop"
    click("新建行程")
    L(".destination input").fill("杭州")
    L(".generate-btn").click()
    expect(L(".loading-state")).to_contain_text("正在恢复进度连接")
    L(".loading-state input").check()
    L('.footer__link[href="/flight"]').click()
    page.wait_for_url("**/flight")
    state["stream"] = "ok"
    L(".el-notification").get_by_text("点击查看杭州行程").click()
    page.wait_for_url("**/guide")
    see_plan()
    if w == 1440:
        # Open both drawers after resizing while they were hidden.
        page.set_viewport_size({"width": 375, "height": 667})
        expect(L(".folio")).to_be_hidden()
        state["detail"] = trip
        L(".history-btn").click()
        expect(L(".history-item").first).to_be_in_viewport()
        L(".history-item").first.click()
        L(".el-drawer:visible").first.wait_for(state="hidden")
        click("旅行顾问")
        expect(L(".reference")).to_be_in_viewport()
        close_drawer()
        page.set_viewport_size({"width": w, "height": h})
        expect(L(".folio")).to_be_visible()
    assert page.evaluate("window.geoRequests") == 0
    assert not errors, errors
    print("PASS", w, flush=True)


with sync_playwright() as p:
    browser = p.chromium.launch(channel="chrome", headless=True, args=["--no-proxy-server"])
    for w, h in [(1440, 900), (390, 844), (320, 844)]:
        requests, errors = [], []
        state = {"stream": "failed", "detail": trip, "vip": int(w != 320), "history_unavailable": w == 1440}
        context = browser.new_context(viewport={"width": w, "height": h}, reduced_motion="reduce")
        page = context.new_page()
        page.set_default_timeout(6500)
        page.on("pageerror", lambda e, caught=errors: caught.append(str(e)))
        page.on(
            "response",
            lambda r: (
                print(r.status, urlparse(r.url).path, flush=True)
                if r.status >= 400 and r.request.resource_type == "script"
                else None
            ),
        )
        page.route("**/*", handle)
        page.add_init_script("""
            localStorage.token=JSON.stringify({accessToken:'local-fixture'})
            window.geoRequests = 0
            navigator.geolocation.getCurrentPosition = (_, denied) => {
              window.geoRequests++
              denied({code:1,message:'denied'})
            }
        """)
        L = page.locator

        def pos(sel, locator=L):
            return round(locator(sel).first.bounding_box()["y"])

        def click(label, tab=page):
            tab.get_by_role("button", name=label, exact=True).click()

        try:
            test_guide()
        except Exception:
            print(errors, L("body").inner_text()[:600])
            shot("error")
            raise
        finally:
            context.close()
    browser.close()
