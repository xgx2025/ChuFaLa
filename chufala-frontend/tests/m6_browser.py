"""Replay an upgraded legacy record and a confirmed plan in the built share page."""

import json
import mimetypes
from urllib.parse import unquote, urlsplit

from m4_browser import DIST, ORIGIN, OUT, fixture
from playwright.sync_api import sync_playwright


def check_share(browser, width, plan, expected):
    ctx = browser.new_context(
        viewport={"width": width, "height": 850}, timezone_id="Asia/Shanghai", service_workers="block"
    )
    page = ctx.new_page()
    page.set_default_timeout(8000)
    page.add_init_script("""
        localStorage.setItem('token', JSON.stringify({accessToken:'mock',refreshToken:'mock'}))
        localStorage.setItem('userInfo', JSON.stringify({info:{id:'17',username:'测试'}}))
    """)
    errors, requests = [], []
    page.on("pageerror", lambda error: errors.append(str(error)))
    path = "/api/agent/plan/" + plan["planId"]

    def handle(route):
        req = route.request
        if not req.url.startswith(ORIGIN + "/"):
            return route.abort()
        url = unquote(urlsplit(req.url).path)
        if url.startswith("/api/"):
            if url == path:
                requests.append((req.method, req.headers.get("authorization")))
                if len(requests) == 1:
                    return route.abort()
                return route.fulfill(json={"code": 0, "data": plan})
            return route.fulfill(json={"code": 0, "data": []})
        file = DIST / ("index.html" if url == "/share" else url[1:])
        if file.is_file() and file.resolve().is_relative_to(DIST.resolve()):
            return route.fulfill(
                path=file,
                content_type="application/javascript"
                if file.suffix == ".js"
                else mimetypes.guess_type(file)[0],
            )
        return route.abort()

    ctx.route("**/*", handle)
    try:
        page.goto(ORIGIN + "/share?id=" + plan["planId"])
        page.get_by_role("button", name="重新加载").click()
        for _ in range(2):
            page.locator(".activity-name").get_by_text(expected, exact=True).first.wait_for()
            card = page.locator("#share-card").inner_text()
            budget = plan["budgetSummary"]
            assert f"¥{budget['total']:,.0f}" in card
            if "餐饮费用" in budget["missing"]:
                assert "餐饮费用" in card
            else:
                food = next(row for row in budget["breakdown"] if row["category"] == "餐饮费用")
                row = page.locator("#share-card .budget-card .item").filter(has_text="餐饮")
                assert f"¥{food['amount']:,.0f}" in row.inner_text()
            if len(requests) == 2:
                page.reload()
        assert requests == [("GET", "Bearer mock")] * 3, requests
        assert not errors, errors
        print("PASS", width, "share", plan["version"], flush=True)
    finally:
        ctx.close()


if __name__ == "__main__":
    legacy = json.loads((OUT / "m6-legacy.json").read_text(encoding="utf-8"))
    updated = json.loads(fixture("confirm.json"))["plan"]
    assert legacy["version"] == 1 and not legacy.get("planning") and updated["version"] == 2
    with sync_playwright() as playwright:
        browser = playwright.chromium.launch(channel="chrome", headless=True)
        try:
            for width in (1440, 390):
                check_share(browser, width, legacy, "茶园")
                check_share(browser, width, updated, "丝绸博物馆")
        finally:
            browser.close()
