"""Desktop native-component actions and public receipt checks in isolated headless Edge."""
import argparse
import asyncio
from contextlib import redirect_stdout
import http.cookiejar
import io
import json
import sys

from playwright.async_api import async_playwright, expect
from m0_smoke import API, BASE, ROOT, request
from m5_03_smoke import write_json
from m6_01_smoke import PUBLIC, token


async def main(run, fixture_run=None, *, source=None, user=None, base=BASE,
               evidence_prefix='m6-03', cookie_path=None):
    source = source if source is not None else json.loads((ROOT / '.dev' / f'm6-01-{fixture_run}-fixture.json').read_text(encoding='utf-8'))
    user = user if user is not None else json.loads((ROOT / '.dev/m2-03-fixture.json').read_text(encoding='utf-8'))['users']['owner']
    if base == 'http://127.0.0.1:8092':
        from m6_05_lifecycle import target
        target()
    else:
        assert base == 'http://127.0.0.1:8091'
    assert source['complete'] and source['base'] == base
    evidence = ROOT / 'docs/delivery/evidence' / f'{evidence_prefix}-browser-{run}.json'
    private = ROOT / '.dev' / f'{evidence_prefix}-browser-{run}.json'
    assert not evidence.exists() and not private.exists()
    scope = source['scopes'][0]
    prefix = API + '/instances/' + scope
    checks, errors, trace, shots = [], [], [], []
    stage = 'fresh UI-only resources in an independent batch'

    def check(ok, name):
        checks.append({'check': name, 'passed': bool(ok)})
        assert ok, name

    def call(method, path, body=None, public=False):
        assert path.startswith(prefix + '/') or public and path.startswith(PUBLIC + '/')
        with redirect_stdout(io.StringIO()):
            status, value = request(method, path, body, user=None if public else user, base=base)
        trace.append({'method': method, 'path': path, 'body': body, 'status': status, 'response': value})
        check(status in (200, 201), method + ' UI fixture API')
        return value

    def create(resource, **body):
        return call('POST', prefix + '/' + resource, {'requestId': token(), **body})

    def create_parcel(card, dispatch=False):
        parcel = create('parcels', route='DIRECT', recipient='界面验收', addressLine2='界面验收地址',
            groups=[{'callsignId': scope, 'recipientCallsign': 'BG4M603UI', 'email': None,
                     'cards': [{'cardId': card['cardId'], 'cardVersion': card['version']}]}])
        if dispatch:
            parcel = call('POST', prefix + '/parcels/' + parcel['parcelId'] + '/dispatch',
                          {'version': parcel['version'], 'method': '邮政', 'trackingNumber': None})
        return parcel

    def parcel_url(parcel):
        return base + '/console/qsl-cards/parcels/' + parcel['parcelId'] + '?callsignId=' + scope

    def card_url(card):
        return base + '/console/qsl-cards/records/' + card['cardId'] + '?callsignId=' + scope

    async def capture(page, name):
        await expect(page.get_by_text('正在加载...', exact=True)).to_have_count(0)
        target = ROOT / 'docs/delivery/evidence' / f'{evidence_prefix}-{run}-{name}.png'
        await page.screenshot(path=str(target), full_page=True)
        shots.append(target.name)

    passed = False
    try:
        design = create('carddesigns', name='M603 独立界面验收', purpose='QSL', enabled=True, qsoCapacity=1)
        batch = create('cardbatches', cardDesignId=design['cardDesignId'], name='界面专属批次', totalQuantity=10, initialAvailable=10)
        cards = []
        for minute in range(3):
            qso = create('qsos', activityId=source['instances'][0]['defaultActivity']['activityId'],
                qsoDate='2026-11-01', timeOn=f'01:{minute:02d}', stationCallsign='BI1M601/P', call='BG4M603UI/P',
                mode='SSB', band='20m', myCity='北京', qth='上海')
            card = create('cards', batchId=batch['batchId'], qsoIds=[qso['qsoId']])
            cards.append(call('POST', prefix + '/cards/' + card['cardId'] + '/complete',
                              {'version': card['version'], 'method': 'HANDWRITTEN'}))
        sent = create_parcel(cards[0], True)
        received = create_parcel(cards[1], True)
        pending = create_parcel(cards[2])
        capability = call('GET', prefix + '/parcels/' + received['parcelId'] + '/receipt-link?groupId=' + received['groups'][0]['groupId'])
        jar = http.cookiejar.LWPCookieJar(str(cookie_path or ROOT / '.dev' / (user['name'] + '.cookies')))
        jar.load(ignore_discard=True)
        async with async_playwright() as playwright:
            browser = await playwright.chromium.launch(channel='msedge', headless=True)
            context = await browser.new_context(viewport={'width': 1440, 'height': 1100}, locale='zh-CN', timezone_id='Asia/Shanghai')
            await context.add_cookies([{'name': c.name, 'value': c.value, 'domain': c.domain, 'path': c.path, 'secure': c.secure} for c in jar])
            page = await context.new_page()
            page.set_default_timeout(20000)
            def console_error(msg):
                if msg.type == 'error' and not msg.text.startswith('Failed to load resource:'):
                    errors.append({'stage': stage, 'type': 'console-error', 'message': msg.text})
            page.on('console', console_error)
            page.on('pageerror', lambda error: errors.append({'stage': stage, 'type': 'pageerror', 'message': str(error)}))
            lost, requests = False, []

            async def lose_first_response(route):
                nonlocal lost
                requests.append(route.request.post_data_json)
                response = await route.fetch()
                if not lost and response.status == 200:
                    lost = True
                    await route.abort('failed')
                else:
                    await route.fulfill(response=response)

            await context.route('**/parcels/' + sent['parcelId'] + '/recall-card', lose_first_response)
            stage = 'recall UI retains the exact request after a lost successful response'
            await page.goto(parcel_url(sent))
            await page.get_by_role('button', name='登记已实际取回', exact=True).click()
            await page.get_by_label('原因／备注（选填）').fill('实际取回；界面丢响应验证')
            await page.get_by_role('button', name='确认登记已实际取回', exact=True).click()
            try:
                await expect(page.get_by_text('操作结果待核对', exact=True)).to_be_visible(timeout=20000)
            except Exception:
                await capture(page, 'recall-failed')
                raise
            await page.get_by_role('button', name='重试原请求', exact=True).click()
            await expect(page.get_by_role('button', name='重试原请求', exact=True)).not_to_be_visible()
            stored = call('GET', prefix + '/parcels/' + sent['parcelId'])
            check(lost and len(requests) == 2 and requests[0] == requests[1] and len(stored['recalls']) == 1,
                  'lost response replays exact command without a second physical recall')
            await expect(page.get_by_role('button', name='撤销错误登记', exact=True)).to_be_visible()
            await capture(page, 'recall')
            stage = 'cancel erroneous recall through required-reason modal'
            await page.get_by_role('button', name='撤销错误登记', exact=True).click()
            await expect(page.get_by_role('button', name='确认撤销错误取回登记', exact=True)).to_be_disabled()
            await page.get_by_label('撤销原因（必填）').fill('已核实选错卡片')
            await page.get_by_role('button', name='确认撤销错误取回登记', exact=True).click()
            await expect(page.get_by_role('button', name='登记已实际取回', exact=True)).to_be_visible()
            stored = call('GET', prefix + '/parcels/' + sent['parcelId'])
            check(stored['recalls'][0]['cancellation']['reason'] == '已核实选错卡片', 'cancellation reason and original recall remain')
            stage = 'remove a made Card without reopening production'
            await page.goto(parcel_url(pending))
            await page.get_by_role('button', name='移出待寄', exact=True).click()
            await page.get_by_role('button', name='确认移出待寄', exact=True).click()
            await expect(page.get_by_role('dialog').filter(has=page.get_by_text('移出待寄', exact=True))).to_be_hidden(timeout=20000)
            check(call('GET', prefix + '/parcels/' + pending['parcelId'])['terminated'], 'empty parcel ends through UI')
            check(call('GET', prefix + '/cards/' + cards[2]['cardId'])['stage'] == 'MADE', 'removed physical Card remains made')
            stage = 'anonymous 375px receipt and then management void without a physical return'
            public_context = await browser.new_context(viewport={'width': 375, 'height': 812}, locale='zh-CN')
            public_page = await public_context.new_page()
            public_page.on('pageerror', lambda error: errors.append({'stage': stage, 'type': 'public-pageerror', 'message': str(error)}))
            await public_page.goto(base + capability['path'])
            await public_page.locator('#confirm').click()
            await public_page.locator('#submit').click()
            await expect(public_page.locator('#time-settings')).to_be_visible()
            await expect(public_page.locator('#action')).to_be_hidden()
            original_parcel = call('GET', prefix + '/parcels/' + received['parcelId'])
            await page.goto(card_url(cards[1]))
            await page.get_by_role('button', name='作废卡片', exact=True).click()
            await expect(page.get_by_role('button', name='确认作废卡片', exact=True)).to_be_disabled()
            await page.get_by_label('作废原因', exact=False).fill('收卡后发现污损，另制新卡补寄')
            await page.get_by_role('button', name='确认作废卡片', exact=True).click()
            await expect(page.get_by_role('button', name='确认作废卡片', exact=True)).not_to_be_visible()
            check(call('GET', prefix + '/cards/' + cards[1]['cardId'])['voiding'] is not None, 'confirmed postal Card is voided through native modal')
            check(call('GET', prefix + '/parcels/' + received['parcelId']) == original_parcel, 'void leaves original parcel and receipt byte-equivalent as JSON')
            await expect(page.get_by_text('已作废（保留耗用）', exact=True).first).to_be_visible()
            await capture(page, 'confirmed-card-void')
            await public_page.reload()
            await expect(public_page.locator('#time-settings')).to_be_visible()
            await expect(public_page.locator('#action')).to_be_hidden()
            await capture(public_page, 'receipt-after-void-375')
            old = source['publicReceipts'][0]['body']
            await public_page.goto(base + PUBLIC + '#' + '/'.join(old[k] for k in ('parcelId', 'groupId', 'token')))
            await expect(public_page.locator('#resend-note')).to_be_visible()
            check(await public_page.evaluate('document.documentElement.scrollWidth <= innerWidth'), 'public resend notice fits 375px')
            await capture(public_page, 'old-receipt-resend-375')
            check(call('GET', prefix + '/cardbatches/' + batch['batchId'])['available'] == 7, 'UI movements and void never return consumed stock')
            check(not errors, 'no uncaught plugin or public-page JavaScript errors')
            await browser.close()
        passed = True
    except Exception as error:
        errors.append({'stage': stage, 'type': type(error).__name__, 'message': str(error)})
    finally:
        write_json(private, {'passed': passed, 'stage': stage, 'trace': trace, 'errors': errors})
        write_json(evidence, {'passed': passed, 'stage': stage, 'checks': checks, 'screenshots': shots, 'errorCount': len(errors)})
        print(evidence_prefix + ' browser', 'PASS' if passed else 'FAIL', len(checks), stage)
    return passed


if __name__ == '__main__':
    sys.stdout.reconfigure(encoding='utf-8')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--run', required=True)
    parser.add_argument('--fixture-run', required=True)
    args = parser.parse_args()
    raise SystemExit(0 if asyncio.run(main(args.run, args.fixture_run)) else 1)
