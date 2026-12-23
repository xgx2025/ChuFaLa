"""Replay synthetic ChatReplayIT output in the built UI. No network requests leave the browser."""

import json
import mimetypes
import os
from pathlib import Path
from urllib.parse import unquote, urlsplit

from playwright.sync_api import sync_playwright

ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / "chufala-backend/chufala-web/target"
DIST = ROOT / "chufala-frontend" / os.getenv("GUIDE_DIST", "dist")
ORIGIN = "http://127.0.0.1:17821"


def fixture(name):
    return (OUT / ("m4-" + name)).read_text(encoding="utf-8")


def run(browser, width, widget, mode):
    context = browser.new_context(
        viewport={"width": width, "height": 850},
        timezone_id="Asia/Shanghai",
        service_workers="block",
    )
    page = context.new_page()
    page.set_default_timeout(8000)
    errors = []
    actions = []
    chats = []
    submissions = []
    page.on("pageerror", lambda error: errors.append(str(error)))
    page.add_init_script("""
        localStorage.setItem('token', JSON.stringify({accessToken:'mock',refreshToken:'mock'}))
        localStorage.setItem('userInfo', JSON.stringify({info:{id:'17',username:'测试',vip:1}}))
    """)
    plan = json.loads(fixture("original.json"))
    events = fixture("proposal.sse")
    card = json.loads(json.loads(events.splitlines()[6][5:]))
    path = "/api/agent/plan/" + plan["planId"]
    assert card["planId"] == plan["planId"]
    current = plan
    cursors = []
    headers = {"X-Conversation-Id": "85", "X-Message-Id": "86"}

    def handle(route):
        nonlocal current
        req = route.request
        if not req.url.startswith(ORIGIN + "/"):
            return route.abort()
        url = unquote(urlsplit(req.url).path)
        if url.startswith("/api/"):
            data = []
            if url == "/api/agent/plan/history":
                data = [dict(plan, id=plan["planId"], createTime="2030-03-01")]
            elif url == "/api/agent/plan" and req.method == "POST":
                submissions.append(req.post_data_json)
                data = "mock-plan"
            elif url == "/api/agent/progress/mock-plan":
                return route.fulfill(
                    content_type="text/event-stream",
                    body="id:1\nevent:complete\ndata:" + json.dumps(plan) + "\n\n",
                )
            elif url == path:
                data = current
            elif url == "/api/agent/chat" and req.method == "POST":
                chats.append(req.post_data_json)
                return route.fulfill(
                    headers=headers,
                    content_type="text/event-stream",
                    body=events[: events.index("id:3")],
                )
            elif url == "/api/agent/chat/stream/86":
                cursors.append(req.headers.get("last-event-id"))
                return route.fulfill(
                    content_type="text/event-stream",
                    body=events[events.index("id:2") :],
                )
            elif url == "/api/agent/chat/85":
                data = [
                    {
                        "id": "86",
                        "role": "assistant",
                        "content": "请比较",
                        "generationStatus": "COMPLETED",
                        "proposal": card,
                        "createTime": "2030-04-01 00:00:01",
                    }
                ]
            elif url.startswith(path + "/proposals/"):
                action = url.split("/")[-1]
                actions.append((action, req.post_data_json))
                assert url == path + "/proposals/" + card["proposalId"] + "/" + action
                assert (
                    req.method == "POST"
                    and req.headers.get("authorization") == "Bearer mock"
                )
                if mode == "stale":
                    current = json.loads(fixture("confirm.json"))["plan"]
                    return route.fulfill(status=409, json={"message": "重新比较"})
                data = (
                    {"status": "REJECTED"}
                    if action == "reject"
                    else json.loads(fixture(action + ".json"))
                )
                current = data.get("plan", current)
                card["status"] = data["status"]
                if action == "confirm":
                    card["appliedVersion"] = 2
                    if mode == "retry" and len(actions) == 1:
                        return route.abort()
            return route.fulfill(json={"code": 0, "data": data})
        file = DIST / ("index.html" if url in ("/guide", "/share", "/flight") else url[1:])
        if file.is_file() and file.resolve().is_relative_to(DIST.resolve()):
            return route.fulfill(
                path=file,
                content_type="application/javascript"
                if file.suffix == ".js"
                else mimetypes.guess_type(file)[0],
            )
        return route.abort()

    context.route("**/*", handle)
    try:
        page.goto(ORIGIN + "/guide")
        page.wait_for_load_state("networkidle")
        if mode == "retry" and not widget:
            page.get_by_placeholder("例如：张家界", exact=True).fill("杭州")
            date = page.get_by_placeholder("选择日期")
            date.fill("2030-04-01")
            date.press("Enter")
            page.locator(".constraints summary").click()
            fields = page.locator(
                ".constraints input[placeholder='景点全名，逗号分隔']"
            )
            fields.first.fill("午后展馆")
            fields.last.fill("午后展馆")
            page.locator(".generate-btn").click()
            page.get_by_text("请确认同一景点是必去还是避开").wait_for()
            assert not submissions
            fields.last.fill("")
            page.locator(".constraints input[type=checkbox]").check()
            page.locator(".generate-btn").click()
            page.locator(".time").first.wait_for()
            assert (
                len(submissions) == 1
                and submissions[0]["constraints"] == plan["planning"]["constraints"]
            )
        else:
            page.locator(".history-btn").click()
            page.locator(".history-item").first.click()
        page.locator(".time").first.wait_for()
        assert "09:00" in page.locator(".time").first.inner_text()
        assert "餐饮费用" in page.locator(".notes").inner_text()
        page.locator(".day-nav nav button").nth(1).click()
        page.locator("#itinerary-day-1 input[type=checkbox]").last.check()
        root = page.locator(".smart-assistant" if widget else ".chat-main")
        if widget:
            page.locator('.footer__link[href="/flight"]').click()
            root.locator(".floating-btn").click()
            root.locator(".trip-link input").check()
        else:
            page.locator(".day-nav .primary").click()
        entry = root.locator("input[type=text]").last
        entry.fill("第二天下雨，只换上午的室外景点")
        entry.press("Enter")
        diff = root.locator(".proposal")
        diff.wait_for()
        root.get_by_text("已完成", exact=True).last.wait_for()
        assert (
            len(chats) == 1
            and chats[0]["planId"] == plan["planId"]
            and chats[0]["baseVersion"] == 1
        )
        assert chats[0]["lockedIds"] == ["15"] and cursors == ["2"] and not actions
        assert diff.count() == 1 and all(
            s in diff.inner_text()
            for s in [
                "茶园",
                "丝绸博物馆",
                "1.44km",
                "0.96km",
                "湖滨客舍",
                "1675.00",
                "1635.00",
                "13:00",
            ]
        )
        assert diff.evaluate("e => e.scrollWidth <= e.clientWidth + 1")
        if mode == "reject":
            diff.get_by_text("保留原安排").click()
            diff.get_by_text("已拒绝", exact=False).wait_for()
            assert actions == [("reject", {"confirmed": True, "baseVersion": 1})]
        else:
            diff.get_by_text("确认调整").click()
            if mode == "stale":
                diff.get_by_text("打开最新行程", exact=True).click()
                if widget:
                    page.locator('.footer__link[href="/guide"]').click()
                page.locator(".result-banner").get_by_text("第 2 版").wait_for(
                    state="attached"
                )
            else:
                diff.get_by_text("重试确认调整").click()
                diff.get_by_text("撤销调整").wait_for()
                assert (
                    actions == [("confirm", {"confirmed": True, "baseVersion": 1})] * 2
                )
                page.reload()
                page.wait_for_load_state("networkidle")
                if widget:
                    root.locator(".floating-btn").click()
                else:
                    page.get_by_role("button", name="旅行顾问", exact=True).click()
                diff.get_by_text("撤销调整").click()
                diff.get_by_text("已撤销", exact=False).wait_for()
                assert actions[-1] == ("undo", {"confirmed": True, "baseVersion": 2})
        page.goto(ORIGIN + "/share?id=" + plan["planId"])
        page.wait_for_load_state("networkidle")
        page.locator(".activity-name").get_by_text(
            "丝绸博物馆" if mode == "stale" else "茶园"
        ).first.wait_for()
        assert "09:00" in page.locator(".activity-time-badge").first.inner_text()
        assert not errors, errors
        print("PASS", width, "widget" if widget else "guide", mode, flush=True)
    except Exception:
        print(page.locator("body").inner_text()[-750:], actions, chats, errors)
        raise
    finally:
        context.close()


if __name__ == "__main__":
    with sync_playwright() as p:
        browser = p.chromium.launch(channel="chrome", headless=True)
        try:
            for mode in ("retry", "reject", "stale"):
                for widget in (False, True):
                    for width in (1440, 390):
                        run(browser, width, widget, mode)
        finally:
            browser.close()
