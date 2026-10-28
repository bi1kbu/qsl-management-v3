"""Read-only anonymous receipt UI checks for existing M5-01 confirmed fixtures.

Uses independent headless Edge at desktop and 390px widths. It only allows GET
and POST receipt/view, never confirms or changes business data, and never saves
receipt fragments or tokens in public evidence.
"""
import argparse
import asyncio
from datetime import datetime, timezone
import json
from pathlib import Path
import re
import sys
from urllib.parse import urlsplit

from playwright.async_api import async_playwright, expect

ROOT = Path(__file__).resolve().parents[1]
BASE = 'http://127.0.0.1:8091'
PUBLIC = '/apis/api.qsl.halo.run/v1alpha1/receipt'


async def main(run):
    fixture = json.loads((ROOT / '.dev/m5-01-verified-fixture.json').read_text(encoding='utf-8'))
    assert fixture['complete'] and fixture['base'] == BASE
    pairs = list(zip(fixture['publicBodies'], fixture['publicConfirmed']))
    assert {value['cards'][0]['type'] for _, value in pairs} == {'EYEBALL_ONLINE', 'QSL'}
    output = ROOT / 'docs/delivery/evidence' / f'm5-01-receipt-browser-{run}.json'
    assert not output.exists(), 'Use a fresh run to preserve earlier evidence'
    tokens = [body['token'] for body, _ in pairs]
    checks, errors, screenshots, requests = [], [], [], []
    report = {'at': datetime.now(timezone.utc).isoformat(), 'browser': 'independent anonymous headless Edge',
              'scope': 'public receipt desktop and 390px only; excludes backend narrow-screen acceptance',
              'checks': checks, 'errors': errors, 'requests': requests, 'screenshots': screenshots}

    def sanitized(value):
        value = str(value)
        for token in tokens:
            value = value.replace(token, '[redacted]')
        return re.sub(r'#[^\s"<>]+', '#[redacted]', value)

    def check(condition, label):
        checks.append({'check': label, 'passed': bool(condition)})
        if not condition:
            raise AssertionError(label)
        print('PASS: ' + label, flush=True)

    private_values = set()
    for path, value in fixture['snapshot'].items():
        if '/eyeball-exchanges/' in path:
            facts = value.get('fields', {})
            private_values.update(v for v in (value.get('source'), facts.get('location'), facts.get('message')) if v)
        elif '/cards/' in path and value.get('eyeball'):
            facts = value['eyeball']['fields']
            private_values.update(v for v in (facts.get('location'), facts.get('message')) if v)

    try:
        async with async_playwright() as playwright:
            browser = await playwright.chromium.launch(channel='msedge', headless=True)
            for device, width, height in [('desktop', 1440, 1000), ('public390', 390, 844)]:
                context = await browser.new_context(viewport={'width': width, 'height': height},
                    locale='zh-CN', timezone_id='Asia/Shanghai')
                page = await context.new_page()
                page.set_default_timeout(15000)
                page.on('pageerror', lambda error: errors.append({'kind': 'pageerror', 'message': sanitized(error)}))
                page.on('response', lambda response: errors.append({'kind': 'http', 'status': response.status,
                    'path': urlsplit(response.url).path}) if response.status >= 400 else None)

                async def readonly(route):
                    req = route.request
                    path = urlsplit(req.url).path
                    allowed = req.method in ('GET', 'HEAD') or (req.method == 'POST' and path == PUBLIC + '/view')
                    requests.append({'method': req.method, 'path': path, 'allowed': allowed,
                                     'withoutCookie': 'cookie' not in req.headers})
                    if allowed:
                        await route.continue_()
                    else:
                        errors.append({'kind': 'unexpected-write', 'method': req.method, 'path': path})
                        await route.abort()

                await page.route('**/*', readonly)
                for body, expected in pairs:
                    card = expected['cards'][0]
                    kind = card['type']
                    label = device + ' ' + kind
                    assert expected['confirmedAt'], 'Fixture receipt must already be confirmed'
                    fragment = '/'.join(body[k] for k in ('parcelId', 'groupId', 'token'))
                    async with page.expect_response(lambda response: response.request.method == 'POST' and urlsplit(response.url).path == PUBLIC + '/view') as response:
                        await page.goto(BASE + PUBLIC + '#' + fragment)
                    public = await (await response.value).json()
                    await expect(page.locator('#content')).to_be_visible()
                    await expect(page.locator('#result')).to_contain_text('已确认收到')
                    check(public == expected, label + ' reads the unchanged already-confirmed anonymous receipt')
                    cards_text = await page.locator('#cards').inner_text()
                    if kind == 'EYEBALL_ONLINE':
                        check('线上眼球卡' in cards_text and card['cardId'] in cards_text and
                              f"交换时间（UTC）：{card['exchangeDate']} {card['exchangeTime']}" in cards_text,
                              label + ' shows type, card ID and UTC exchange date/time')
                        check(all(value not in cards_text for value in private_values) and
                              all(label not in cards_text for label in ('地点', '留言', '来源')) and
                              await page.locator('#cards table').count() == 0,
                              label + ' excludes source/location/message and artificial QSO table')
                    else:
                        qso = card['qsos'][0]
                        check('QSL 卡' in cards_text and all(qso[k] in cards_text for k in ('qsoDate', 'mode', 'band')) and
                              await page.locator('#cards table').count() == 1 and '交换时间（UTC）' not in cards_text,
                              label + ' preserves the original QSO date/mode/band summary')
                    check(not await page.locator('#confirm').is_visible() and not await page.locator('#submit').is_visible(),
                          label + ' confirmed receipt exposes no usable confirmation action')
                    check(await page.evaluate('document.documentElement.scrollWidth <= window.innerWidth'),
                          label + ' content fits viewport without horizontal page overflow')
                    target = output.with_name(output.stem + '-' + device + '-' + kind.lower() + '.png')
                    await page.screenshot(path=str(target), full_page=True)
                    screenshots.append(str(target.relative_to(ROOT)).replace('\\', '/'))
                await context.close()
            await browser.close()
        check(not errors and all(item['allowed'] for item in requests) and
              all(item['withoutCookie'] for item in requests if item['method'] == 'POST'),
              'fresh contexts use no login and receipt/view omits cookies; all requests are read-only without HTTP/page errors')
    except Exception as error:
        report['failure'] = sanitized(error)
        print('FAIL: ' + sanitized(error), flush=True)
    report['passed'] = 'failure' not in report and all(item['passed'] for item in checks)
    report['testCount'] = len(checks)
    output.write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n', encoding='utf-8', newline='\n')
    print('REPORT: ' + str(output.relative_to(ROOT)), flush=True)
    return 0 if report['passed'] else 1


if __name__ == '__main__':
    sys.stdout.reconfigure(encoding='utf-8')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--run', default=datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S'))
    args = parser.parse_args()
    raise SystemExit(asyncio.run(main(args.run)))
