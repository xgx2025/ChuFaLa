"""Offline browser checks. Reuse the authenticated chat fixture and intercept every image."""
import json
import os
import threading
from http.server import ThreadingHTTPServer

from playwright.sync_api import expect, sync_playwright

from chat_progress_browser import CHAT, DIST, ROOT, Local, frame

OUT = ROOT.parent / "target/chat-photos/screens"
OSS = "https://chufala.oss-cn-shenzhen.aliyuncs.com/"
PLACES = ["张家界国家森林公园", "袁家界", "天子山", "金鞭溪", "黄石寨", "十里画廊", "天门山"]
PHOTOS = [
    {"name": name, "url": OSS + f"00000000-0000-4000-8000-{i:012d}.jpg"}
    for i, name in zip([2, 3, 1, 4, 5, 6, 7], PLACES)
]
TABLE = "| 景点 | 图片地址 |\n| --- | --- |\n" + "".join(
    f"| {p['name']} | {p['url']} |\n" for p in PHOTOS
)
BASELINE = bool(os.getenv("PHOTOS_BASELINE"))
BROKEN = {"name": "金鞭溪", "url": OSS + "00000000-0000-4000-8000-000000000099.jpg"}
INLINE = [
    {"name": name, "url": OSS + f"00000000-0000-4000-8000-{i:012d}.jpg"}
    for i, name in enumerate(["天门山国家森林公园", "张家界大峡谷", "杨家界风景区"], 21)
]


def peaks(sky, sun, rock, trees, heights):
    """Small distinct mountain silhouettes for intercepted responses, never a product fallback."""
    pillars = "".join(
        f'<use href="#spire" transform="translate({i * 49} {y}) scale({1 + i % 3 * 0.3} 1)"/>'
        for i, y in enumerate(heights)
    )
    return f"""<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 480 300">
      <defs>
        <linearGradient id="sky" x2="0" y2="1"><stop stop-color="{sky}"/>
          <stop offset=".7" stop-color="#ffeacc"/></linearGradient>
        <linearGradient id="mist" x2="0" y2="1"><stop stop-color="#fff" stop-opacity="0"/>
          <stop offset=".68" stop-color="#fff" stop-opacity=".74"/>
          <stop offset="1" stop-color="#fff" stop-opacity="0"/></linearGradient>
        <g id="spire"><path d="M-15 1L10 0 19 58 14 85 26 280H-32L-14 113 -18 84Z" fill="{rock}"/>
          <path d="M-15 1L4 0 -8 50 -4 100 -15 138 -12 206 -32 280 -14 113 -18 84Z" fill="#ffe5ac" opacity=".55"/>
          <path d="M-21 6Q-26-3-12-4Q-3-18 4-7Q19-8 16 3Z" fill="{trees}"/></g>
      </defs>
      <rect width="480" height="300" fill="url(#sky)"/><circle cx="{sun}" cy="83" r="40" fill="#fff6d6"/>
      <path d="M0 80L120 166 180 102 235 138 330 79 450 174 480 90V300H0" fill="{rock}" opacity=".3"/>
      {pillars}<path fill="url(#mist)" d="M0 112h480v156H0z"/>
      <path d="M0 152Q98 203 134 246L230 268 394 228 480 170V300H0" fill="{trees}"/>
      <path d="M120 146l198-7-62 9zm136 33 216-8-96 11z" fill="white" opacity=".64"/>
    </svg>""".encode()


def check(browser, server, width, widget):
    origin = f"http://127.0.0.1:{server.server_port}"
    ctx = browser.new_context(
        viewport={"width": width, "height": 900 if width > 400 else 844},
        service_workers="block", timezone_id="Asia/Shanghai",
    )
    loads, forbidden, errors = [], [], []
    artwork = {
        PHOTOS[0]["url"]: (ROOT / "src/assets/guide-peaks.svg").read_bytes(),
        PHOTOS[1]["url"]: peaks("#ffd396", 309, "#845c50", "#493d42",
                                [74, 114, 160, 82, 38, 176, 216, 187, 167, 92, 63]),
        PHOTOS[2]["url"]: peaks("#9ad8ec", 132, "#306682", "#18434b",
                                [82, 108, 172, 212, 165, 132, 84, 52, 107, 152, 185]),
        PHOTOS[3]["url"]: peaks("#96dcca", 240, "#3c9786", "#154644",
                                [41, 57, 86, 128, 150, 210, 194, 163, 130, 65, 50]),
        PHOTOS[4]["url"]: peaks("#ffdeb0", 166, "#90633f", "#4a5544",
                                [106, 53, 114, 160, 120, 76, 63, 53, 70, 120, 162]),
        PHOTOS[5]["url"]: peaks("#c8d8fd", 312, "#5b6595", "#353e65",
                                [51, 73, 96, 123, 110, 120, 144, 110, 84, 95, 44]),
        PHOTOS[6]["url"]: peaks("#ffc1bb", 202, "#87556a", "#473554",
                                [175, 149, 118, 93, 139, 128, 55, 79, 88, 129, 159]),
        INLINE[0]["url"]: peaks("#94c8ff", 270, "#567e97", "#204e59",
                                [57, 68, 109, 94, 55, 131, 154, 124, 117, 80, 64]),
        INLINE[1]["url"]: peaks("#85caca", 220, "#397773", "#123f40",
                                [35, 61, 83, 138, 168, 185, 149, 120, 81, 93, 41]),
        INLINE[2]["url"]: peaks("#ffc483", 135, "#9f614f", "#4e3c43",
                                [70, 84, 108, 175, 133, 101, 84, 107, 62, 50, 62]),
    }

    def route_request(route):
        request = route.request
        url = request.url
        if url.startswith(origin + "/"):
            return route.continue_()
        key = url.split("?")[0]
        if key in artwork and "?x-oss-process=image/resize," in url:
            assert "referer" not in request.headers
            loads.append(key)
            return route.fulfill(body=artwork[key], content_type="image/svg+xml")
        if key == BROKEN["url"] and "?x-oss-process=image/resize," in url:
            loads.append(key)
            return route.fulfill(status=404)
        if "tracker.invalid" in url or url.startswith(OSS):
            forbidden.append(url)
        return route.abort()

    ctx.route("**/*", route_request)
    ctx.add_init_script("""if (!localStorage.token) {
        localStorage.token = JSON.stringify({accessToken:'first',refreshToken:'fake'})
        localStorage.userInfo = JSON.stringify({info:{id:'17',username:'旅客甲'}})
    }""")
    page = ctx.new_page()
    page.on("pageerror", lambda error: errors.append(str(error)))
    page.set_default_timeout(8000)
    page.goto(origin + ("/flight" if widget else "/guide"), wait_until="networkidle")
    entry = page.locator(".floating-btn") if widget else page.get_by_role(
        "button", name="旅行顾问", exact=True
    )
    entry.click()
    forbidden.clear()
    field = page.locator(".chat-input input" if widget else ".chat-input textarea")
    last = page.locator(".message.assistant" if widget else ".message-row.ai").last
    body = last.locator(".markdown-body")
    gallery = last.locator(".reply-photos")
    photos = gallery.locator("img")

    def send(text):
        field.fill(text)
        field.press("Enter")
        expect(last.get_by_role("button", name="停止生成")).to_be_visible()
        run = list(server.runs.values())[-1]
        run.progress(2, ("ATTRACTIONS", "DONE"))
        return run

    def finish(run, cards=None, seq=4):
        run.row["generationStatus"] = "COMPLETED"
        data = ""
        if cards:
            run.row["photos"] = cards
            data = {"messageId": run.mid, "conversationId": run.cid, "photos": cards}
        run.events.put(frame(seq, "complete", data))
        run.events.put(None)
        expect(last.locator(".progress-toggle")).to_have_text("已处理")

    def shot(label):
        if not BASELINE:
            assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")
            assert last.evaluate("el => el.scrollWidth <= el.clientWidth + 1")
            expect(body).not_to_contain_text("aliyuncs")
            expect(last).not_to_contain_text("Invalid Date")
        tag = "widget" if widget else "guide"
        page.screenshot(path=OUT / f"{tag}-{width}-{label}.png", animations="disabled")
        if widget and label == "java-sse":
            page.locator(".chat-window").screenshot(path=OUT / f"widget-{width}-detail.png")

    def scroll_to(element):
        element.evaluate("""el => {
            const container = el.closest('.chat-body, .chat-messages')
            container.scrollTop += el.getBoundingClientRect().top - container.getBoundingClientRect().top - 12
        }""")

    def check_seven(label):
        more = last.get_by_role("button", name="展开其余 4 张")
        expect(more).to_be_visible()
        expect(photos).to_have_count(3)
        assert not set(loads).intersection(p["url"] for p in PHOTOS[3:]), loads
        shot(label)
        more.click()
        expect(photos).to_have_count(7)
        for i, photo in enumerate(PHOTOS):
            image = photos.nth(i)
            expect(image).to_have_attribute("alt", photo["name"])
            assert image.get_attribute("src").split("?")[0] == photo["url"]
            image.scroll_into_view_if_needed()
            expect(image).to_have_js_property("complete", True)
            assert image.evaluate("el => el.naturalWidth > 0")
        assert sorted(x for x in loads if x in {p["url"] for p in PHOTOS[3:]}) == sorted(
            p["url"] for p in PHOTOS[3:]
        ), loads
        expect(last.locator("figcaption")).to_have_text(PLACES)
        scroll_to(gallery.first)
        shot(label + "-expanded")
        last.get_by_role("button", name="收起图片").click()
        expect(photos).to_have_count(3)

    if BASELINE:
        run = send("展示一下张家界这七个景点的图片")
        run.text(3, TABLE)
        finish(run)
        expect(body).to_contain_text("aliyuncs")
        expect(body.locator("img")).to_have_count(0)
        print("before", width, "links", body.locator("a").count(),
              "overflow", body.evaluate("el => Math.max(...[...el.querySelectorAll('*')].map(e=>e.scrollWidth-e.clientWidth))"))
        shot("before")
        ctx.close()
        return

    if os.getenv("CHAT_PHOTO_REPLAY"):
        seven = os.getenv("CHAT_PHOTO_REPLAY") == "seven"
        capture = ROOT.parent / "chufala-backend/chufala-web/target" / (
            "chat-seven.json" if seven else "chat-photos.json"
        )
        sample = json.loads(capture.read_text(encoding="utf-8"))
        question, row = sample["history"]["data"]
        assert row["photos"] == (PHOTOS if seven else PHOTOS[:3])
        page.route(origin + CHAT, lambda route: route.fulfill(
            content_type="text/event-stream", body=sample["sse"],
            headers={"X-Message-Id": row["id"], "X-Conversation-Id": row["conversationId"]},
        ))
        page.route(origin + CHAT + "/" + row["conversationId"],
                   lambda route: route.fulfill(json=sample["history"]))
        field.fill(question["content"])
        field.press("Enter")
        for label in ("java-sse", "java-history"):
            if label == "java-history":
                loads.clear()
                page.reload(wait_until="networkidle")
                entry.click()
            expect(body.locator(".reply-text p").first).to_have_text(row["content"])
            if seven:
                check_seven("seven-" + label)
                continue
            expect(photos).to_have_count(3)
            for i, photo in enumerate(row["photos"]):
                expect(photos.nth(i)).to_have_attribute("alt", photo["name"])
                assert photos.nth(i).get_attribute("src").split("?")[0] == photo["url"]
                expect(photos.nth(i)).to_have_js_property("complete", True)
                assert photos.nth(i).evaluate("el => el.naturalWidth > 0")
            shot(label)
        assert not errors and not forbidden and not server.runs, (errors, forbidden)
        ctx.close()
        return

    run = send("第一次去张家界，推荐哪些景点？")
    run.text(3, "**张家界国家森林公园**适合安排一整天。\n\n")
    run.text(4, "先去**袁家界**近看石柱，再到**天子山**远眺峰林。")
    expect(body).to_contain_text("远眺峰林")
    expect(photos).to_have_count(0)
    run.events.put(None)
    expect(last.locator(".reply-progress")).to_contain_text("正在重新连接")
    run.events.put(frame(4, "delta", "再到天子山远眺峰林。"))
    finish(run, PHOTOS[:3], 5)
    expect(photos).to_have_count(3)
    assert server.replays[-1] == (run.mid, "4")
    assert body.inner_text().count("峰林") == 1
    for i, name in enumerate(PLACES[:3]):
        expect(photos.nth(i)).to_have_attribute("alt", name)
        assert photos.nth(i).get_attribute("src").split("?")[0] == PHOTOS[i]["url"]
        expect(photos.nth(i)).to_have_js_property("complete", True)
        assert photos.nth(i).evaluate("el => el.naturalWidth > 0")
    assert sorted(loads) == sorted(p["url"] for p in PHOTOS[:3])
    shot("default")
    page.reload(wait_until="networkidle")
    entry.click()
    expect(photos).to_have_count(3)
    expect(last.locator(".progress-toggle")).to_have_text("已处理")
    assert len(server.runs) == 1
    run = send("只展示袁家界的照片")
    run.text(3, "袁家界的看点是从观景台近看独立石柱。")
    finish(run, [PHOTOS[1]])
    expect(photos).to_have_count(1)
    expect(photos).to_have_attribute("alt", "袁家界")
    expect(photos).to_have_js_property("complete", True)
    shot("single")
    run = send("展示一下张家界这七个景点的图片")
    run.text(3, TABLE[:80])
    expect(body).to_contain_text("张家界国家森林公园")
    expect(body).not_to_contain_text("aliyuncs")
    run.text(4, TABLE[80:])
    run.events.put(None)
    expect(last.locator(".reply-progress")).to_contain_text("正在重新连接")
    run.events.put(frame(4, "delta", TABLE[80:]))
    finish(run, PHOTOS, 5)
    assert server.replays[-1] == (run.mid, "4")
    expect(photos).to_have_count(3)
    expect(body).to_contain_text("天门山")
    expect(body.locator("table")).to_have_count(0)
    check_seven("explicit")
    loads.clear()
    page.reload(wait_until="networkidle")
    entry.click()
    check_seven("seven-history")
    assert len(server.runs) == 3
    run = send("只看金鞭溪的照片")
    run.text(3, "金鞭溪适合沿溪散步。")
    finish(run, [BROKEN])
    expect(last).to_contain_text("图片暂不可用")
    expect(body).to_contain_text("沿溪散步")
    shot("unavailable")
    run = send("只要文字，介绍天子山")
    run.text(3, "天子山适合看峰林。 [游览须知](https://guide.example.org/visit)\n\n"
                "![伪图](https://tracker.invalid/a.jpg) <img src='https://tracker.invalid/b.png'> "
                "[危险](javascript:alert(1)) [图片](https://tracker.invalid/c.jpg)")
    finish(run)
    expect(body.locator("a")).to_have_count(1)
    expect(body.locator("a")).to_have_attribute("href", "https://guide.example.org/visit")
    expect(last.locator(".markdown-body img, .reply-photos, iframe, script")).to_have_count(0)
    run = send("还有其他景点图片吗？")
    run.text(3, "暂时没有可用的景点照片。可以沿金鞭溪散步。")
    finish(run, [{"name": "金鞭溪", "url": "https://tracker.invalid/photo.jpg"}])
    expect(gallery).to_have_count(0)
    expect(body).to_contain_text("沿金鞭溪散步")
    shot("no-photo")
    run = send("看看以前的记录")
    run.text(3, TABLE)
    finish(run)
    page.reload(wait_until="networkidle")
    entry.click()
    expect(body).to_contain_text("天子山")
    expect(body.locator("table, img, a")).to_have_count(0)
    expect(gallery).to_have_count(0)
    shot("legacy")
    run = send("我最近打算去张家界旅游，你有什么推荐和建议吗？")
    run.text(3, "## 张家界推荐（核心看点）\n\n**天门山国家森林公园** 可乘索道上山，沿途俯瞰盘山公路。\n（hasPhoto：有配")
    expect(body).to_contain_text("索道")
    expect(body).not_to_contain_text("hasPhoto")
    run.text(4, "图）\n\n**张家界大峡谷** 适合近看峡谷溪流，体验玻璃桥。\n（hasPhoto：有配图）\n\n"
                "**杨家界风景区** 以峰墙和天然长城的地貌著称。\n（hasPhoto：有配图）\n\n"
                "## 行程建议\n\n- 第一天可先去天门山国家森林公园，次日再游览杨家界风景区。")
    finish(run, INLINE, 5)
    for label in ("inline", "inline-history"):
        if label == "inline-history":
            page.reload(wait_until="networkidle")
            entry.click()
        expect(photos).to_have_count(3)
        expect(body).not_to_contain_text("hasPhoto")
        expect(body).not_to_contain_text("有配图")
        for i, card in enumerate(INLINE):
            name = card["name"]
            expect(body.locator(".reply-text > p").nth(i)).to_contain_text(name)
            photo = photos.nth(i)
            expect(photo).to_have_attribute("alt", name)
            assert photo.get_attribute("src").split("?")[0] == card["url"]
            assert photo.evaluate("""img => img.closest('.reply-photos').parentElement
                .previousElementSibling.textContent.includes(img.alt)""")
            assert photo.evaluate("""img => img.compareDocumentPosition(
                img.closest('.reply-text').querySelectorAll('h2')[1]) & Node.DOCUMENT_POSITION_FOLLOWING""")
            photo.scroll_into_view_if_needed()
            expect(photo).to_have_js_property("complete", True)
        scroll_to(body.locator("h2").first)
        shot(label)
        scroll_to(body.locator(".reply-text > p").last)
        shot(label + "-end")
        if not widget and width == 1440 and label == "inline":
            page.set_viewport_size({"width": width, "height": 1330})
            scroll_to(last)
            expect(body.locator("h2").first).to_be_in_viewport()
            expect(body.locator("h2").last).to_be_in_viewport()
            shot("inline-full")
            page.set_viewport_size({"width": width, "height": 900})
    run = send("分别介绍袁家界和天子山")
    run.text(3, "1. **袁家界** 看石柱。\n2. **天子山** 看峰林。\n\n## 住宿建议\n\n可以住在武陵源。")
    finish(run, PHOTOS[1:3])
    expect(body.locator("li img")).to_have_count(2)
    expect(body.locator("li").first.locator("img")).to_have_attribute("alt", "袁家界")
    expect(body.locator("li").last.locator("img")).to_have_attribute("alt", "天子山")
    run = send("再讲讲袁家界、天子山和金鞭溪")
    run.text(3, "### 袁家界\n近看石柱。\n\n**天子山** 远看峰林。\n**金鞭溪** 沿溪散步。\n\n## 交通\n\n按需换乘。")
    finish(run, PHOTOS[1:4])
    expect(body.locator("p + div .reply-photos img")).to_have_count(3)
    expect(body.locator("figcaption")).to_have_text(PLACES[1:4])
    run = send("用表格对比袁家界和天子山，附上配图")
    run.text(3, "| 景点 | 看点 |\n|---|---|\n| 袁家界 | 石柱 |\n| 天子山 | 峰林 |\n\n建议上午出发。")
    finish(run, PHOTOS[1:3])
    expect(body.locator("[data-reply-table] + div .reply-photos img")).to_have_count(2)
    expect(body.locator("[data-reply-table] img")).to_have_count(0)
    assert not errors and not forbidden and not server.unexpected, (errors, forbidden, server.unexpected)
    ctx.close()


if __name__ == "__main__":
    assert (DIST / "index.html").is_file()
    OUT.mkdir(exist_ok=True, parents=True)
    with ThreadingHTTPServer(("127.0.0.1", 0), Local) as server, sync_playwright() as pw:
        threading.Thread(target=server.serve_forever, daemon=True).start()
        browser = pw.chromium.launch(channel="chrome", headless=True, args=["--no-proxy-server"])
        try:
            for width in (1440, 390):
                for widget in ([False] if BASELINE else [False, True]):
                    server.runs, server.replays, server.stops, server.unexpected = {}, [], [], []
                    check(browser, server, width, widget)
                    print(width, "widget" if widget else "guide", "passed", flush=True)
        finally:
            browser.close()
            server.shutdown()
