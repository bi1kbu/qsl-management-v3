"""Read-only card-detail navigation regression against isolated Halo 8091.

Requires the existing M4-04 fixture and Playwright with Edge. Authentication
reuses m0_smoke; no browser window or business write is performed.
Usage: python tools/m4_05_navigation.py --output <evidence.json>
"""

import argparse
import asyncio
from datetime import datetime, timezone
import http.cookiejar
import json
from pathlib import Path
import sys

from playwright.async_api import async_playwright

from m0_smoke import API, BASE, ROOT, STATE, session


async def scenario(context, callsign_id, card_id, delay):
    page = await context.new_page()
    page.set_default_timeout(15000)
    events = []
    started = asyncio.Event()
    release = asyncio.Event()
    completed = asyncio.Event()
    target = f"{API}/instances/{callsign_id}/cards/{card_id}"
    detail = f"{BASE}/console/qsl-cards/records/{card_id}?callsignId={callsign_id}"
    listing = f"{BASE}/console/qsl-cards/records?callsignId={callsign_id}"

    def request_event(request):
        if API in request.url:
            events.append({"event": "request", "method": request.method,
                           "path": request.url.removeprefix(BASE)})

    def response_event(response):
        if API in response.url and response.status >= 400:
            events.append({"event": "error", "status": response.status,
                           "path": response.url.removeprefix(BASE)})

    page.on("request", request_event)
    page.on("response", response_event)
    page.on("pageerror", lambda error: events.append({"event": "pageerror", "message": str(error)}))

    async def hold(route):
        response = await route.fetch()
        started.set()
        await release.wait()
        await route.fulfill(response=response)
        completed.set()

    if delay is not None:
        await page.route(BASE + target + delay, hold)
    try:
        if delay is None:
            async with page.expect_response(BASE + target + "/actions"):
                await page.goto(detail)
        else:
            await page.goto(detail)
            await asyncio.wait_for(started.wait(), 20)
        await page.get_by_role("button", name="返回卡片记录", exact=True).click()
        # click() can finish while the lazy route component is still resolving.
        # Release only after the list mounts, so the old detail scope is disposed.
        await page.wait_for_url(listing)
        await page.get_by_role("button", name="查询卡片", exact=True).wait_for()
        events.append({"event": "list-mounted", "path": listing.removeprefix(BASE)})
        after_leave = len(events)
        if delay is not None:
            release.set()
            await asyncio.wait_for(completed.wait(), 10)
        await page.wait_for_timeout(1000)
        errors = [event for event in events if event["event"] in ("error", "pageerror")]
        invalid = [event for event in events if "/undefined/" in event.get("path", "")]
        stale = [event for event in events[after_leave:]
                 if event["event"] == "request" and event["path"].startswith(target)]
        return {"scenario": "normal return" if delay is None else f"return before {delay or 'content'} response",
                "passed": not errors and not invalid and not stale, "events": events}
    except Exception as error:
        return {"scenario": f"return with delay {delay!r}", "passed": False,
                "failure": str(error), "events": events}
    finally:
        release.set()
        await page.close()


async def main(output):
    fixture = json.loads((ROOT / ".dev" / "m4-04-verified-fixture.json").read_text(encoding="utf-8"))
    assert fixture["complete"], "M4-04 fixture must be complete"
    admin = json.loads(STATE.read_text(encoding="utf-8"))["admin"]
    session(admin)
    jar = http.cookiejar.LWPCookieJar(str(ROOT / ".dev" / (admin["name"] + ".cookies")))
    jar.load(ignore_discard=True)
    async with async_playwright() as playwright:
        browser = await playwright.chromium.launch(channel="msedge", headless=True)
        context = await browser.new_context(viewport={"width": 1440, "height": 1000}, locale="zh-CN")
        await context.add_cookies([{"name": cookie.name, "value": cookie.value,
                                   "domain": cookie.domain, "path": cookie.path,
                                   "secure": cookie.secure} for cookie in jar])
        checks = []
        for delay in (None, "/status", "", "/actions"):
            checks.append(await scenario(context, fixture["instance"]["callsignId"],
                                         fixture["objects"]["received"]["cardId"], delay))
        await browser.close()
    result = {"at": datetime.now(timezone.utc).isoformat(), "browser": "headless Edge, 1440x1000",
              "passed": all(check["passed"] for check in checks), "checks": checks}
    output.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8", newline="\n")
    for check in checks:
        print(("PASS" if check["passed"] else "FAIL") + ": " + check["scenario"])
    return 0 if result["passed"] else 1


if __name__ == "__main__":
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    raise SystemExit(asyncio.run(main(args.output)))
