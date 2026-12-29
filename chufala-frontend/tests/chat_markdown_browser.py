"""Check Markdown layout with streamed fixture replies in both chat surfaces."""

import threading
from http.server import ThreadingHTTPServer

from playwright.sync_api import expect, sync_playwright

from chat_progress_browser import CHAT, DIST, ROOT, Local

OUT = ROOT.parent / "target/chat-markdown/screens"
INTRO = "我来帮您规划张家界之行。我先确认一下实时天气和可选景点。"
TITLE = "张家界 · 明天起行程建议（12/29 起）"
WEATHER = """**天气参考（实时预报）**

| 日期 | 天气 | 气温 |
| --- | --- | --- |
| 12/29（明天） | 多云 | 2.3～10.2℃ |
| 12/30 | 少云 | 2.2～12.2℃ |
| 12/31 | 小雨 | 6.8～14℃ |
| 1/1 | 多云 | 2.7～6.2℃ |
"""
NOTES = """
山上气温比市区更低，早晚有霜冻，建议穿羽绒服，并带上防滑鞋、手套和帽子。12/31 有小雨，适合安排黄龙洞等室内或溶洞项目，或者安排返程。

**重点景点**

- **张家界国家森林公园**（武陵源区金鞭路279号）：袁家界、天子山、金鞭溪都集中在这里，建议至少留两天时间。
- **天门山国家森林公园**：乘索道到山顶看玻璃栈道和天门洞，离市区近，可以安排在抵达当天或返程当天。
- **溪布老街**：适合傍晚散步，品尝当地小吃。

### 行程安排

1. 上午留给山间步道，中午在附近休息。
2. 返程前预留充足时间。

> 出发前请再次核对景区开放时间和当天的天气。
"""
WIDE = """### 交通方案对比

| 项目 | 出发地点 | 目的地 | 上车时间 | 到达时间 | 票价 | 原因及注意事项 |
| --- | --- | --- | :---: | :---: | ---: | --- |
| 方案一 | 机场 | 市区 | 08:30 | 09:25 | 30 元 | 预留时间取行李 |
| 方案二 | 高铁站 | 景区 | 12:00 | 13:30 | 25 元 | 出站后沿指示牌前往客运站，提前确认班车的发车时间。带大件行李的话，可以先到酒店寄存，再轻装前往景区。 |
"""


def check(browser, server, width, widget=False):
    origin = f"http://127.0.0.1:{server.server_port}"
    ctx = browser.new_context(viewport={"width": width, "height": 948 if width > 600 else 844},
                              service_workers="block", reduced_motion="reduce")
    ctx.route("**/*", lambda r: r.continue_() if r.request.url.startswith(origin + "/") else r.abort())
    ctx.add_init_script("""localStorage.token=JSON.stringify({accessToken:'first',refreshToken:'fake'});
        localStorage.userInfo=JSON.stringify({info:{id:'17',username:'旅客甲',vip:1}})""")
    page = ctx.new_page()
    page.set_default_timeout(6000)
    errors = []
    page.on("pageerror", lambda e: errors.append(str(e)))
    page.goto(origin + ("/flight" if widget else "/guide"), wait_until="networkidle")
    entry = page.locator(".floating-btn") if widget else page.get_by_role("button", name="旅行顾问", exact=True)
    entry.click()
    if not widget:
        if width > 1500:
            page.get_by_role("button", name="全屏对话").click()
        page.locator(".model-picker .trigger").click()
        page.locator(".model-picker .option", has_text="DeepSeek").click()
    page.mouse.move(0, 0)
    field = page.locator(".chat-input input" if widget else ".chat-input textarea")
    last = page.locator(".message.assistant" if widget else ".message-row.ai").last
    body = last.locator(".reply-text")
    table = body.locator("table")
    panel = page.locator(".chat-messages" if widget else ".chat-body")
    tag = f"{'widget' if widget else 'guide'}-{width}"

    def send(text):
        field.fill(text)
        with page.expect_request(lambda r: r.method == "POST" and r.url == origin + CHAT):
            field.press("Enter")
        expect(last.get_by_role("button", name="停止生成")).to_be_visible()
        return list(server.runs.values())[-1]

    def measure():
        return table.evaluate("""t => {
            const width = el => Math.round(el.getBoundingClientRect().width)
            return {body: width(t.closest('.reply-text')), table: width(t), row: width(t.rows[0]),
                    overflow: t.parentElement.scrollWidth - t.parentElement.clientWidth}
        }""")

    def shot(label):
        table.evaluate("""t => {
            const p = t.closest('.chat-body, .chat-messages')
            p.scrollTop += t.getBoundingClientRect().top - p.getBoundingClientRect().top
                - (p.clientHeight < 400 ? 16 : 298)
        }""")
        page.screenshot(path=OUT / f"{tag}-{label}.png", animations="disabled")
        if width == 1912 and label == "weather":
            rect = last.bounding_box()
            page.screenshot(path=OUT / "weather-preview.png", animations="disabled",
                            clip={"x": rect["x"] - 20, "y": rect["y"] - 16,
                                  "width": rect["width"] + 40, "height": 650})

    run = send("明天准备去张家界玩，帮我做一下旅行规划")
    run.progress(2, ("WEATHER", "DONE"))
    run.text(3, INTRO)
    run.text(4, "## " + TITLE + "\n\n" + WEATHER)
    expect(table.locator("tbody tr")).to_have_count(4)
    streamed = measure()
    run.text(5, NOTES)
    run.end(6)
    expect(last.locator(".progress-toggle")).to_have_text("已处理")
    expect(body).to_contain_text("再次核对")
    shot("weather")
    finished = measure()
    print(tag, streamed, finished, flush=True)
    for box in (streamed, finished):
        assert abs(box["row"] - box["body"]) <= 3 and box["overflow"] <= 1, box
    expect(body.locator("h2")).to_have_text(TITLE)
    expect(table.locator("td[data-weather]")).to_have_count(4)
    assert table.locator("td[data-weather]").first.evaluate(
        "cell => getComputedStyle(cell, '::before').backgroundImage.includes('/weather/')")
    assert table.evaluate("""t => [...t.rows].every(row => row.offsetHeight < 50)""")
    expect(body.locator("blockquote")).to_have_count(1)
    expect(body.locator("ul > li")).to_have_count(3)
    assert panel.evaluate("el => el.scrollWidth <= el.clientWidth + 1")
    run = send("再对比一下交通方案")
    run.text(2, WIDE)
    expect(table.locator("tbody tr")).to_have_count(2)
    viewport = body.locator("[data-reply-table]")
    if widget or width < 600:
        viewport.evaluate("el => el.scrollLeft = 120")
    run.text(3, "\n以上时间供参考。")
    run.end(4)
    expect(body).to_contain_text("以上时间供参考")
    if widget or width < 600:
        assert viewport.evaluate("el => Math.abs(el.scrollLeft - 120) < 1"), "续写时横向阅读位置丢失"
        viewport.evaluate("el => el.scrollLeft = 0")
    expect(table.locator("td").nth(3)).to_have_css("text-align", "center")
    expect(table.locator("td").nth(5)).to_have_css("text-align", "right")
    assert table.locator("th").nth(1).evaluate("""th => {
        const s = getComputedStyle(th)
        return th.clientHeight - parseFloat(s.paddingTop) - parseFloat(s.paddingBottom)
            <= parseFloat(s.lineHeight) + 1
    }""")
    shot("wide")
    if widget or width < 600:
        assert measure()["overflow"] > 0
        assert table.evaluate("""t => {
            const el = t.parentElement, cell = t.rows[1].cells[0]
            const left = cell.getBoundingClientRect().left
            el.scrollLeft = el.scrollWidth
            return el.scrollLeft > 0 && Math.abs(cell.getBoundingClientRect().left - left) < 1
        }""")
        shot("scrolled")
    assert panel.evaluate("el => el.scrollWidth <= el.clientWidth + 1")
    assert last.evaluate("el => el.scrollWidth <= el.clientWidth + 1")
    page.reload(wait_until="networkidle")
    entry.click()
    expect(page.locator(".reply-text h2")).to_have_text(TITLE)
    expect(page.locator(".reply-text [data-reply-table]")).to_have_count(2)
    expect(table.locator("td").nth(5)).to_have_css("text-align", "right")
    assert not errors and not server.unexpected, (errors, server.unexpected)
    ctx.close()


if __name__ == "__main__":
    assert (DIST / "index.html").is_file()
    OUT.mkdir(exist_ok=True, parents=True)
    with ThreadingHTTPServer(("127.0.0.1", 0), Local) as server, sync_playwright() as pw:
        threading.Thread(target=server.serve_forever, daemon=True).start()
        browser = pw.chromium.launch(channel="chrome", headless=True, args=["--no-proxy-server"],
                                     ignore_default_args=["--hide-scrollbars"])
        try:
            for width, widget in [(1912, False), (1440, False), (390, False), (320, False),
                                  (1440, True), (390, True)]:
                server.runs, server.replays, server.stops, server.unexpected = {}, [], [], []
                check(browser, server, width, widget)
        finally:
            browser.close()
            server.shutdown()
