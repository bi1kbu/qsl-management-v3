"""Run maintained desktop parcel interactions against fresh M701 8092 data."""

import asyncio
import argparse
from datetime import datetime, timezone
import http.cookiejar
import json

from playwright.async_api import async_playwright, expect
from m0_smoke import ROOT, request
from m6_03_browser import main
from m6_05_lifecycle import target, wait_plugin
from m6_05_recovery import TARGET, write
from m7_01_platform import VERSION


async def settled_card(owner, stamp):
    prior = sorted((ROOT / '.dev').glob('m7-01-parcel-ui-browser-*.json'))[-1]
    trace = json.loads(prior.read_text(encoding='utf-8'))['trace']
    card = [row['response'] for row in trace if row['method'] == 'POST' and row['path'].endswith('/cards')][1]
    status, current = request('GET', '/apis/console.api.qsl.halo.run/v1alpha1/instances/' + card['callsignId'] + '/cards/' + card['cardId'], user=owner, base=TARGET)
    assert status == 200 and current['voiding']
    cookie = http.cookiejar.LWPCookieJar(str(ROOT / '.dev' / ('m0-restore-' + owner['name'] + '.cookies')))
    cookie.load(ignore_discard=True)
    image_name = 'm7-01-parcel-ui-' + stamp + '-confirmed-card-settled.png'
    async with async_playwright() as p:
        browser = await p.chromium.launch(channel='msedge', headless=True)
        context = await browser.new_context(viewport={'width': 1440, 'height': 1100}, locale='zh-CN')
        await context.add_cookies([{'name': c.name, 'value': c.value, 'domain': c.domain, 'path': c.path, 'secure': c.secure} for c in cookie])
        page = await context.new_page()
        page.set_default_timeout(20000)
        await page.goto(TARGET + '/console/qsl-cards/records/' + card['cardId'] + '?callsignId=' + card['callsignId'])
        await expect(page.get_by_text('已作废（保留耗用）', exact=True)).to_be_visible()
        await page.wait_for_load_state('networkidle')
        await expect(page.get_by_text('正在加载...', exact=True)).to_have_count(0)
        await page.screenshot(path=str(ROOT / 'docs/delivery/evidence' / image_name), full_page=True)
        await browser.close()
    write(ROOT / 'docs/delivery/evidence' / ('m7-01-desktop-settled-' + stamp + '.json'),
          {'base': TARGET, 'passed': True, 'checks': [{'check': 'voided card and subordinate panels finish loading', 'passed': True}],
           'screenshots': [image_name]})


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--readback', action='store_true', help='capture the existing card after every panel has loaded')
    args = parser.parse_args()
    target()
    wait_plugin(True, VERSION)
    folder = sorted(path for path in (ROOT / '.dev/m7-01').glob('parcel-flow-*') if path.is_dir())[-1]
    source = json.loads((folder / 'fixture.json').read_text(encoding='utf-8'))
    owner = json.loads((ROOT / '.dev/m7-01/platform-users.json').read_text(encoding='utf-8'))['owner']
    stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')
    if args.readback:
        asyncio.run(settled_card(owner, stamp))
        passed = True
    else:
        passed = asyncio.run(main(stamp, source=source, user=owner, base=TARGET,
                                 evidence_prefix='m7-01-parcel-ui',
                                 cookie_path=ROOT / '.dev' / ('m0-restore-' + owner['name'] + '.cookies')))
    raise SystemExit(0 if passed else 1)
