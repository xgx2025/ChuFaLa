"""在已构建的酒店页回放筛选和分页。运行 python tests/hotel_browser.py [构建目录]。"""

import mimetypes
import sys
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

from playwright.sync_api import expect, sync_playwright

ORIGIN = "http://localhost:8881"
DIST = Path(sys.argv[1] if len(sys.argv) > 1 else "dist").resolve()


def run(browser, width):
    page = browser.new_page(viewport={"width": width, "height": 844}, locale="zh-CN")
    page.set_default_timeout(6000)
    page.add_init_script("""
        localStorage.setItem('token', JSON.stringify({accessToken: 'mock'}))
        localStorage.setItem('geoInfo', JSON.stringify({lat: 30, lng: 120}))
    """)
    calls = []
    fail = False
    errors = []
    page.on("pageerror", lambda error: errors.append(str(error)))

    def handle(route):
        url = urlsplit(route.request.url)
        if not route.request.url.startswith(ORIGIN + "/"):
            return route.abort()
        if url.path == "/api/user/info":
            return route.fulfill(json={"code": 0, "data": {"username": "测试", "id": 1}})
        if url.path == "/api/hotels/list":
            query = parse_qs(url.query)
            calls.append(query)
            if fail:
                return route.fulfill(json={"code": 4000, "message": "加载失败"})
            more = "cursor" not in query
            hotel = dict(id=1 if more else 2, name="湖畔酒店", city="杭州", address="北山街",
                         stars=5, price=2200, facilities="游泳池,含早餐")
            rows = [] if "city" in query else [hotel]
            data = {"data": rows, "hasMore": bool(rows and more), "nextCursor": "page2" if more else None}
            return route.fulfill(json={"code": 0, "data": data})
        file = DIST / ("index.html" if url.path == "/hotel" else url.path[1:])
        if file.is_file() and file.resolve().is_relative_to(DIST):
            mime = "application/javascript" if file.suffix == ".js" else mimetypes.guess_type(file)[0]
            return route.fulfill(path=file, content_type=mime)
        return route.abort()

    page.route("**/*", handle)
    page.goto(ORIGIN + "/hotel")
    cards = page.locator("a.hotel-card")
    expect(cards).to_have_count(1)
    assert page.evaluate("document.documentElement.scrollWidth === innerWidth")
    assert page.locator(".filters-section").bounding_box()["height"] <= 72

    def button(name):
        page.get_by_role("button", name=name, exact=True).click()

    def choose(group, label):
        page.locator(f'.filter-toggle[aria-label^="{group}"]').click()
        with page.expect_request("**/api/hotels/list?*"):
            page.locator(".option").filter(has_text=label).click()
        expect(cards).to_have_count(1)

    choose("星级", "五星级")
    assert calls[-1]["stars"] == ["5"]
    choose("价格", "¥2000 以上")
    assert calls[-1]["minPrice"] == ["2000"] and "maxPrice" not in calls[-1]
    choose("设施", "游泳池")
    button("含早餐")
    button("完成")
    expect(cards).to_have_count(1)
    assert calls[-1]["facilities"] == ["游泳池", "含早餐"]
    button("移除游泳池")
    expect(cards).to_have_count(1)
    assert calls[-1]["facilities"] == ["含早餐"]

    fail = True
    button("加载更多酒店")
    expect(cards).to_have_count(1)
    expect(page.get_by_text("加载失败，点击重试")).to_be_visible()
    fail = False
    button("加载失败，点击重试")
    expect(cards).to_have_count(2)
    assert calls[-1]["cursor"] == ["page2"]
    choose("排序", "评分最高")
    assert calls[-1]["sort"] == ["rating"] and "cursor" not in calls[-1]

    page.locator("#hotel-city").fill("无结果")
    button("搜索酒店")
    expect(page.get_by_text("没有找到符合条件的酒店")).to_be_visible()
    previous = len(calls)
    button("重置筛选条件")
    expect(cards).to_have_count(1)
    assert len(calls) == previous + 1
    assert set(calls[-1]) == {"size", "sort", "userLat", "userLng"}
    assert not errors, errors
    page.close()


if __name__ == "__main__":
    with sync_playwright() as playwright:
        browser = playwright.chromium.launch(channel="chrome", headless=True)
        for width in (1440, 390):
            run(browser, width)
            print(f"Hotel filters passed at {width}px")
        browser.close()
