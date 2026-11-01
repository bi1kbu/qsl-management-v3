"""Read-only desktop page loading, separate from interactive workflow checks."""

import asyncio
from datetime import datetime, timezone
import http.cookiejar
import json

from playwright.async_api import async_playwright, expect

from m0_smoke import API, ROOT, request
from m6_05_lifecycle import target, wait_plugin
from m6_05_recovery import TARGET, actors, write
from m7_01_platform import VERSION


async def run():
    target()
    wait_plugin(True, VERSION)
    evidence = sorted((ROOT / 'docs/delivery/evidence').glob('m7-01-shared-stock-*.json'))[-1]
    assert json.loads(evidence.read_text(encoding='utf-8'))['passed']
    folder = ROOT / '.dev/m7-01' / evidence.stem.removeprefix('m7-01-')
    fixture = json.loads((folder / 'fixture.json').read_text(encoding='utf-8'))
    assert fixture['base'] == TARGET
    scope = fixture['instances'][-1]['callsignId']
    owner = json.loads((ROOT / '.dev/m7-01/platform-users.json').read_text(encoding='utf-8'))['owner']
    admin, _ = actors()
    stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')
    checks, errors, shots, completed = [], [], [], False
    output = ROOT / 'docs/delivery/evidence'
    groups = [(owner, ['qsl-team', 'qsl-reference/profiles', 'qsl-reference/equipment',
               'qsl-reference/equipment/proposals', 'qsl-reference/bureaus',
               'qsl-contacts/activities', 'qsl-contacts/records', 'qsl-contacts/imports', 'qsl-contacts/fills',
               'qsl-cards/records', 'qsl-cards/stock', 'qsl-cards/create', 'qsl-cards/eyeball',
               'qsl-cards/packing', 'qsl-cards/parcels', 'qsl-cards/received', 'qsl-cards/builds',
               'qsl-callsign/profile', 'qsl-callsign/grants', 'qsl-callsign/audit']),
              (admin, ['qsl-team/assignment', 'qsl-team/grants', 'qsl-audit/logs',
                       'qsl-audit/qsos', 'qsl-audit/cards', 'qsl-shipping'])]
    selected = {'qsl-reference/equipment', 'qsl-contacts/activities', 'qsl-cards/stock',
                'qsl-cards/received', 'qsl-callsign/grants', 'qsl-audit/logs'}
    async with async_playwright() as p:
        browser = await p.chromium.launch(channel='msedge', headless=True)
        try:
            for actor, routes in groups:
                assert request('GET', API + '/instances/' + scope, user=actor, base=TARGET)[0] == 200
                jar = http.cookiejar.LWPCookieJar(str(ROOT / '.dev' / ('m0-restore-' + actor['name'] + '.cookies')))
                jar.load(ignore_discard=True)
                context = await browser.new_context(viewport={'width': 1440, 'height': 1000}, locale='zh-CN')
                context.set_default_timeout(20000)
                await context.add_cookies([{'name': c.name, 'value': c.value, 'domain': c.domain,
                                           'path': c.path, 'secure': c.secure} for c in jar])
                page = await context.new_page()
                page.on('pageerror', lambda error: errors.append(str(error)))
                responses = []
                page.on('response', lambda r: responses.append(r) if r.url.startswith(TARGET + API) else None)
                for route in routes:
                    responses.clear()
                    await page.goto(TARGET + '/console/' + route + '?callsignId=' + scope, wait_until='networkidle')
                    await expect(page.get_by_text('正在加载...', exact=True)).to_have_count(0)
                    content = await page.locator('body').inner_text()
                    good = bool(responses) and all(r.status == 200 for r in responses)
                    good = good and '/console/' + route in page.url and '发生错误' not in content
                    checks.append({'route': route, 'passed': good, 'apiStatuses': [r.status for r in responses]})
                    print(('PASS ' if good else 'FAIL ') + route, flush=True)
                    if not good or route in selected:
                        name = 'm7-01-pages-' + stamp + '-' + route.replace('/', '-') + '.png'
                        await page.screenshot(path=str(output / name), full_page=True)
                        shots.append(name)
                    assert good, route
                await context.close()
            checks.append({'check': 'no uncaught JavaScript errors', 'passed': not errors})
            assert not errors
            completed = True
        finally:
            write(output / ('m7-01-pages-' + stamp + '.json'), {'base': TARGET, 'version': VERSION,
                  'passed': completed, 'viewport': {'width': 1440, 'height': 1000}, 'checks': checks,
                  'screenshots': shots, 'javascriptErrorCount': len(errors),
                  'scope': 'read-only page loading; does not establish every control or visual state'})
            await browser.close()


if __name__ == '__main__':
    asyncio.run(run())
