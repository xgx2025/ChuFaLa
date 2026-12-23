"""Run after --chat and npm run build. Block all outbound requests."""

import json
import mimetypes
from urllib.parse import unquote, urlsplit

from m4_browser import DIST, ORIGIN, OUT, fixture
from playwright.sync_api import expect, sync_playwright


def run(browser, width, mode):
    ctx = browser.new_context(
        viewport={"width": width, "height": 850},
        timezone_id="Asia/Shanghai",
        service_workers="block",
    )
    page = ctx.new_page()
    page.set_default_timeout(8000)
    errors, methods, plans, chats, cursors = [], [], [], [], []
    page.on("pageerror", lambda error: errors.append(str(error)))
    page.add_init_script("""
        localStorage.setItem('token', JSON.stringify({accessToken:'mock',refreshToken:'mock'}))
        localStorage.setItem('userInfo', JSON.stringify({info:{id:'17',username:'测试',vip:1}}))
    """)
    state = {"authorized": False, "tags": [], "revision": None}
    events = (OUT / "m5-source.sse").read_text(encoding="utf-8")
    plan = json.loads(fixture("original.json"))

    def handle(route):
        req = route.request
        if not req.url.startswith(ORIGIN + "/"):
            return route.abort()
        path = unquote(urlsplit(req.url).path)
        if not path.startswith("/api/"):
            file = DIST / ("index.html" if path in ("/guide", "/flight") else path[1:])
            if file.is_file() and file.resolve().is_relative_to(DIST.resolve()):
                return route.fulfill(
                    path=file,
                    content_type="application/javascript" if file.suffix == ".js"
                    else mimetypes.guess_type(file)[0],
                )
            return route.abort()

        data = []
        if path == "/api/agent/preferences":
            assert req.headers.get("authorization") == "Bearer mock"
            methods.append(req.method)
            if len(methods) == 1:
                return route.abort()
            if req.method == "POST":
                assert req.post_data_json == {"consent": True, "tags": ["历史文化"]}
                state.update(authorized=True, tags=["历史文化"], revision="v1")
            if req.method == "PUT":
                body = req.post_data_json
                assert set(body) == {"tags", "revision"} and body["revision"] == state["revision"]
                assert body["tags"] in (["美食探索"], [])
                state.update(tags=body["tags"], revision="v2" if body["tags"] else "v3")
            if req.method == "DELETE":
                state.update(authorized=False, tags=[], revision=None)
            data = state
        if path == "/api/agent/plan" and req.method == "POST":
            plans.append((req.headers.get("x-preference-revision"), req.post_data_json["preferences"]))
            data = "test"
        if path == "/api/agent/progress/test":
            plan["planning"]["preferences"] = state["tags"]
            return route.fulfill(
                content_type="text/event-stream",
                body="id:1\nevent:complete\ndata:" + json.dumps(plan) + "\n\n",
            )
        if path == "/api/agent/chat":
            chats.append(req.post_data_json)
            return route.fulfill(
                headers={"X-Conversation-Id": "85", "X-Message-Id": "86"},
                content_type="text/event-stream",
                body=events[:events.index("id:3")],
            )
        if path == "/api/agent/chat/stream/86":
            cursors.append(req.headers.get("last-event-id"))
            return route.fulfill(content_type="text/event-stream", body=events[events.index("id:2"):])
        return route.fulfill(json={"code": 0, "data": data})

    ctx.route("**/*", handle)
    try:
        page.goto(ORIGIN + ("/flight" if mode == "widget" else "/guide"))
        page.wait_for_load_state("networkidle")
        assert not methods
        if mode == "settings":
            panel = page.locator(".travel-settings")
            page.locator(".interests > summary").click()
            panel.locator("summary").click()
            panel.get_by_text("重新读取", exact=True).click()
            save = panel.get_by_text("授权并保存", exact=True)
            panel.get_by_label("历史文化").check()
            expect(save).to_be_disabled()
            assert methods == ["GET", "GET"]
            panel.get_by_label("同意将所选标签", exact=False).check()
            save.click()
            expect(panel.locator("legend")).to_contain_text("已授权 · 历史文化")
            page.reload()
            page.wait_for_load_state("networkidle")
            page.locator(".interests > summary").click()
            panel.locator("summary").click()
            expect(panel.get_by_label("历史文化")).to_be_checked()
            panel.get_by_label("历史文化").uncheck()
            panel.get_by_label("美食探索").check()
            panel.get_by_text("保存修改").click()
            expect(panel.locator("legend")).to_contain_text("美食探索")
            assert panel.evaluate("e => e.scrollWidth <= e.clientWidth + 1")
            panel.screenshot(path=OUT / f"guide-preferences-{width}.png")
            current = page.locator(".input-card .el-checkbox-group")
            current.get_by_text("自然风光").click()
            use = panel.get_by_label("本次使用已保存标签", exact=False)
            use.check()
            current.get_by_text("历史文化").click()
            expect(use).to_have_count(0)
            current.get_by_text("历史文化").click()
            expect(use).not_to_be_checked()
            use.check()
            page.locator(".generate-btn").click()
            page.locator(".time").first.wait_for()
            assert plans == [("v2", [])]
            page.get_by_role("button", name="新建行程").click()
            page.locator(".interests > summary").click()
            current.get_by_text("自然风光").click()
            panel.locator("summary").click()
            expect(use).not_to_be_checked()
            panel.get_by_text("清除标签", exact=True).click()
            panel.get_by_text("确认清除").click()
            expect(panel.locator("legend")).to_contain_text("已授权 · 未保存标签")
            panel.get_by_text("撤回授权", exact=True).click()
            panel.get_by_text("取消", exact=True).click()
            assert "DELETE" not in methods
            panel.get_by_text("撤回授权", exact=True).click()
            panel.get_by_text("确认撤回").click()
            expect(panel.locator("legend")).to_contain_text("未授权")
            current.get_by_text("自然风光").click()
            with page.expect_request(ORIGIN + "/api/agent/plan"):
                page.locator(".generate-btn").click()
            page.wait_for_load_state("networkidle")
            assert plans[-1] == (None, ["自然风光"])
            assert methods == ["GET", "GET", "POST", "GET", "PUT", "GET", "PUT", "DELETE"]
        else:
            root = page.locator(".smart-assistant" if mode == "widget" else ".chat-main")
            if mode == "widget":
                root.locator(".floating-btn").click()
            else:
                page.get_by_role("button", name="旅行顾问", exact=True).click()
            entry = root.locator("input[type=text]").last
            entry.fill("查资料 杭州云舟馆建筑特色")
            entry.press("Enter")
            root.get_by_text("已完成", exact=True).last.wait_for()
            expect(root).to_contain_text("合成展馆导览第六页")
            text = root.inner_text()
            assert text.count("船形木梁") == 1 and "2035-12-31" in text
            assert cursors == ["2"] and not methods and len(chats) == 1
            assert "tags" not in chats[0] and "revision" not in chats[0]
        assert not errors, errors
        print("PASS", width, mode, flush=True)
    except Exception:
        print(methods, plans, errors, page.locator("body").inner_text()[-900:])
        raise
    finally:
        ctx.close()


if __name__ == "__main__":
    with sync_playwright() as p:
        chrome = p.chromium.launch(channel="chrome", headless=True)
        try:
            for size in (1440, 390):
                for scenario in ("settings", "guide", "widget"):
                    run(chrome, size, scenario)
        finally:
            chrome.close()
