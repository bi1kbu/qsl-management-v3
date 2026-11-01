"""Reproduce site-only menu visibility against real non-superuser sessions."""

import asyncio
from datetime import datetime, timezone
import http.cookiejar
import json

from playwright.async_api import async_playwright, expect

from m0_smoke import API, ROOT, request
from m6_05_lifecycle import target
from m6_05_recovery import TARGET, actors, write


async def main():
    target()
    path = sorted((ROOT / 'docs/delivery/evidence').glob('m7-01-http-*.json'))[-1]
    assert json.loads(path.read_text(encoding='utf-8'))['passed']
    private = ROOT / '.dev/m7-01' / path.stem.replace('m7-01-', '')
    fixture = json.loads((private / 'fixture.json').read_text(encoding='utf-8'))
    stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')
    checks, errors = [], []
    completed = False
    async with async_playwright() as p:
        browser = await p.chromium.launch(channel='msedge', headless=True)
        try:
            for label in ('owner', 'reader', 'admin'):
                user = actors()[0] if label == 'admin' else fixture['users'][label]
                status, _ = request('GET', API + '/audit/instances', user=user, base=TARGET)
                checks.append({'name': label + '全站核查实例接口核验当前权限', 'passed': status == (200 if label == 'admin' else 403),
                               'status': status, 'ac': ['AC-23']})
                jar = http.cookiejar.LWPCookieJar(str(ROOT / '.dev' / ('m0-restore-' + user['name'] + '.cookies')))
                jar.load(ignore_discard=True)
                context = await browser.new_context(viewport={'width': 1440, 'height': 1000}, locale='zh-CN')
                await context.add_cookies([{'name': c.name, 'value': c.value, 'domain': c.domain,
                                           'path': c.path, 'secure': c.secure} for c in jar])
                page = await context.new_page()
                page.on('pageerror', lambda error: errors.append(str(error)))
                route = 'qsl-audit/logs' if label == 'admin' else 'qsl-contacts/records'
                await page.goto(TARGET + '/console/' + route + '?callsignId='
                                + fixture['instances'][0]['callsignId'], wait_until='networkidle')
                if label == 'admin':
                    await expect(page.get_by_text('全站系统日志', exact=True).last).to_be_visible()
                else:
                    await expect(page.get_by_text('BG1M7UI/P', exact=True)).to_be_visible()
                visible = []
                for text in ('全站系统日志', '分呼号通联记录', '分呼号卡片纪录'):
                    matches = page.get_by_text(text, exact=True)
                    if any([await matches.nth(i).is_visible() for i in range(await matches.count())]):
                        visible.append(text)
                check = {'name': label + '侧栏按当前权限显示全站审计入口',
                         'passed': len(visible) == (3 if label == 'admin' else 0),
                         'visibleMenuLabels': visible, 'ac': ['AC-23', 'AC-24']}
                checks.append(check)
                print(('PASS ' if check['passed'] else 'FAIL ') + check['name'], flush=True)
                await page.screenshot(path=str(ROOT / 'docs/delivery/evidence' /
                    ('m7-01-navigation-' + stamp + '-' + label + '.png')), full_page=True)
                if label == 'admin':
                    for child in ('logs', 'qsos', 'cards'):
                        responses = []
                        listener = lambda r: responses.append(r) if r.url.startswith(TARGET + API) else None
                        page.on('response', listener)
                        await page.goto(TARGET + '/console/qsl-audit/' + child + '?callsignId='
                                        + fixture['instances'][0]['callsignId'], wait_until='networkidle')
                        await expect(page.get_by_text('正在加载...', exact=True)).to_have_count(0)
                        checks.append({'name': '超管直达全站审计/' + child, 'passed': bool(responses)
                                       and all(r.status == 200 for r in responses)})
                        page.remove_listener('response', listener)
                await context.close()
            checks.append({'name': '权限回归无未处理JavaScript异常', 'passed': not errors})
            completed = True
        finally:
            await browser.close()
            write(ROOT / 'docs/delivery/evidence' / ('m7-01-navigation-' + stamp + '.json'),
                  {'base': TARGET, 'passed': completed and all(row['passed'] for row in checks), 'checks': checks})
    assert all(row['passed'] for row in checks), 'site-only menus exposed; API results recorded separately'


if __name__ == '__main__':
    asyncio.run(main())
