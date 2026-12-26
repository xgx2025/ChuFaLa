"""Replay ChatReplayIT frames against dist, with no live login, model or transaction."""

import json
import mimetypes
from urllib.parse import unquote, urlsplit

from m4_browser import DIST, ORIGIN, OUT
from playwright.sync_api import sync_playwright


def run(browser, width, widget):
    context = browser.new_context(
        viewport={"width": width, "height": 850}, timezone_id="Asia/Shanghai", service_workers="block"
    )
    page = context.new_page()
    page.set_default_timeout(10000)
    page.add_init_script("""
        localStorage.setItem('token', JSON.stringify({accessToken:'mock',refreshToken:'mock'}))
        localStorage.setItem('userInfo', JSON.stringify({info:{id:'17',username:'测试',vip:1}}))
    """)
    events = (OUT / "m3-draft.sse").read_text(encoding="utf-8")
    cancel = (OUT / "m3-cancelled.sse").read_text(encoding="utf-8")
    draft = json.loads(json.loads(events.splitlines()[6][5:]))
    # Freeze the client clock within the original quote window, keeping the SSE bytes intact.
    page.clock.set_fixed_time((draft["expiresAt"] - 10000) / 1000)
    posts, reconnects, stops, confirmations, errors = [], [], [], [], []
    page.on("pageerror", lambda error: errors.append(str(error)))

    def handle(route):
        request = route.request
        if not request.url.startswith(ORIGIN + "/"):
            return route.abort()
        url = unquote(urlsplit(request.url).path)
        if not url.startswith("/api/"):
            file = DIST / ("index.html" if url in ("/guide", "/flight") else url[1:])
            if file.is_file() and file.resolve().is_relative_to(DIST.resolve()):
                mime = "application/javascript" if file.suffix == ".js" else mimetypes.guess_type(file)[0]
                return route.fulfill(path=file, content_type=mime)
            return route.abort()
        data = []
        if url == "/api/agent/chat" and request.method == "POST":
            posts.append(request.post_data_json["message"])
            body = [
                'id:1\nevent:failed\ndata:"回复中断，请稍后重试"\n\n',
                cancel[:cancel.index("id:3")],
                events[:events.index("id:4")],
            ][len(posts) - 1]
            return route.fulfill(headers={"X-Conversation-Id": "85", "X-Message-Id": str(85 + len(posts))},
                                 content_type="text/event-stream", body=body)
        if url.startswith("/api/agent/chat/stream/"):
            assert request.headers.get("authorization") == "Bearer mock"
            if request.method == "DELETE":
                stops.append(url)
            else:
                reconnects.append((url, request.headers.get("last-event-id")))
                body = cancel if url.endswith("/87") else events
                return route.fulfill(content_type="text/event-stream", body=body[body.index("id:2"):])
        if url == "/api/agent/chat/85":
            data = [{"id":"89", "role":"assistant", "content":"历史中的完整回答", "generationStatus":"COMPLETED"}]
        if url.startswith("/api/hotelOrders/"):
            assert url == "/api/hotelOrders/drafts/" + draft["draftId"] + "/confirm"
            assert request.method == "POST" and request.headers.get("authorization") == "Bearer mock"
            confirmations.append(request.post_data_json)
            if len(confirmations) == 1:
                return route.abort()
            data = "123"
        return route.fulfill(json={"code": 0, "data": data})

    context.route("**/*", handle)
    try:
        page.goto(ORIGIN + ("/flight" if widget else "/guide"))
        page.wait_for_load_state("networkidle")
        root = page.locator(".smart-assistant" if widget else ".chat-main")
        if widget:
            root.locator(".floating-btn").click()
        else:
            page.get_by_role("button", name="旅行顾问", exact=True).click()
        entry = root.get_by_role("textbox").last
        questions = ["测试不可用", "停止本次回答", "核对酒店"]
        for question, status in zip(questions, ["生成失败", "已取消", "已完成"]):
            entry.fill(question)
            entry.press("Enter")
            if status == "已取消":
                root.get_by_text("停止生成", exact=True).click()
            root.get_by_text(status, exact=True).last.wait_for()
        assert posts == questions and not confirmations
        assert stops == ["/api/agent/chat/stream/87"]
        assert reconnects == [("/api/agent/chat/stream/87", "2"), ("/api/agent/chat/stream/88", "3")]
        for text in ("保留片段", "请核对报价"):
            assert root.inner_text().count(text) == 1
        card = root.locator(".booking-draft")
        assert card.count() == 1 and "600.00" in card.inner_text()
        card.get_by_text("确认预订", exact=True).click()
        card.get_by_text("重试确认", exact=True).click()
        card.get_by_text("已创建订单 123").wait_for()
        assert confirmations == [{"confirmed": True}] * 2
        # Simulate a lost terminal after persistence. Keep the reader open until history wins.
        page.evaluate("""() => {
          const fetch = window.fetch.bind(window)
          window.fetch = (url, options) => {
            if (url !== '/api/agent/chat' || options?.method !== 'POST') return fetch(url, options)
            const body = new ReadableStream({
              start(controller) {
                controller.enqueue(new TextEncoder().encode('id:1\\nevent:delta\\ndata:"历史"\\n\\n'))
              }
            })
            return Promise.resolve(new Response(body, {headers:{
              'Content-Type':'text/event-stream', 'X-Conversation-Id':'85', 'X-Message-Id':'89'
            }}))
          }
        }""")
        entry.fill("恢复原消息")
        entry.press("Enter")
        root.get_by_text("历史中的完整回答", exact=True).last.wait_for(timeout=23000)
        assert len(stops) == 1 and len(confirmations) == 2
        assert not errors, errors
        print("PASS", width, "widget" if widget else "guide", "failure, stop, replay, confirm", flush=True)
    except Exception:
        print(posts, reconnects, stops, confirmations, errors, page.locator("body").inner_text()[-420:])
        raise
    finally:
        context.close()


if __name__ == "__main__":
    with sync_playwright() as playwright:
        browser = playwright.chromium.launch(channel="chrome", headless=True)
        try:
            for widget in (False, True):
                for width in (1440, 390):
                    run(browser, width, widget)
        finally:
            browser.close()
