"""M5-01 desktop flow in independent headless Edge on isolated Halo 8091.

Creates one fresh BI1M501UI instance and BOTH stock through HTTP setup, then
performs only the current eye-card workflow through UI. Private fixture files
remain in .dev; the public evidence excludes credentials and cookie values.
"""
import argparse
import asyncio
from datetime import datetime, timezone
import http.cookiejar
import json
import re
from pathlib import Path
import sys
import uuid
from urllib.parse import parse_qs, urlsplit

from playwright.async_api import async_playwright, expect
from m0_smoke import API, BASE, ROOT, STATE, request, session


def write_json(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + '\n', encoding='utf-8', newline='\n')


async def main(run, expected_version):
    private = ROOT / '.dev' / f'm5-01-browser-{run}.json'
    output = ROOT / 'docs/delivery/evidence' / f'm5-01-browser-{run}.json'
    assert not private.exists() and not output.exists(), 'Use a new run; existing fixtures are immutable'
    fixture = {'run': run, 'at': datetime.now(timezone.utc).isoformat(), 'complete': False}
    checks, errors = [], []
    report = {'run': run, 'browser': 'independent headless Edge', 'viewport': '1440x1100',
              'timezone': 'Asia/Shanghai', 'checks': checks, 'errors': errors, 'screenshots': []}
    admin = json.loads(STATE.read_text(encoding='utf-8'))['admin']
    session(admin)

    def persist():
        write_json(private, fixture)

    def check(condition, label):
        checks.append({'check': label, 'passed': bool(condition)})
        if not condition:
            raise AssertionError(label)
        print('PASS: ' + label, flush=True)

    def call(method, target, body=None):
        if method != 'GET':
            own = fixture.get('instance', {}).get('callsignId')
            assert target == API + '/instances' or (own and target.startswith(API + '/instances/' + own + '/'))
        status, value = request(method, target, body, user=admin)
        if status not in (200, 201):
            raise AssertionError(f'HTTP setup/readback {method} {target}: {status}')
        return value

    try:
        report['pluginVersion'] = call('GET', '/apis/plugin.halo.run/v1alpha1/plugins/qsl-management')['spec']['version']
        assert report['pluginVersion'] == expected_version, 'Installed plugin version differs from requested browser target'
        callsign = 'BI1M501UI' + (run[-4:] if list((ROOT / '.dev').glob('m5-01-browser-*.json')) else '')
        fixture['instance'] = call('POST', API + '/instances', {'requestId': str(uuid.uuid4()), 'callsign': callsign})
        persist()
        own = API + '/instances/' + fixture['instance']['callsignId']
        fixture['design'] = call('POST', own + '/carddesigns', {'requestId': str(uuid.uuid4()),
            'name': 'M501 UI 兼用卡款', 'purpose': 'BOTH', 'qsoCapacity': 2, 'enabled': True})
        fixture['batch'] = call('POST', own + '/cardbatches', {'requestId': str(uuid.uuid4()),
            'cardDesignId': fixture['design']['cardDesignId'], 'name': 'M501 UI 共享批次',
            'totalQuantity': 6, 'initialAvailable': 6})
        persist()
        jar = http.cookiejar.LWPCookieJar(str(ROOT / '.dev' / (admin['name'] + '.cookies')))
        jar.load(ignore_discard=True)
        async with async_playwright() as playwright:
            browser = await playwright.chromium.launch(channel='msedge', headless=True)
            context = await browser.new_context(viewport={'width': 1440, 'height': 1100},
                locale='zh-CN', timezone_id='Asia/Shanghai')
            await context.add_cookies([{'name': c.name, 'value': c.value, 'domain': c.domain,
                'path': c.path, 'secure': c.secure} for c in jar])
            page = await context.new_page()
            page.set_default_timeout(20000)
            expect.set_options(timeout=20000)
            page.on('framenavigated', lambda frame: report.setdefault('navigation', []).append(frame.url.removeprefix(BASE)) if frame == page.main_frame else None)
            page.on('pageerror', lambda error: errors.append({'kind': 'pageerror', 'message': str(error)}))
            page.on('response', lambda response: errors.append({'kind': 'http', 'status': response.status,
                'path': response.url.removeprefix(BASE)}) if API in response.url and response.status >= 400 else None)

            async def shot(label):
                target = output.with_name(output.stem + '-' + label + '.png')
                await page.screenshot(path=str(target), full_page=True)
                report['screenshots'].append(str(target.relative_to(ROOT)).replace('\\', '/'))

            async def fill(label, value):
                await page.get_by_label(label, exact=True).fill(value)

            await page.goto(f'{BASE}/console/qsl-cards/eyeball/new?callsignId={fixture["instance"]["callsignId"]}')
            await fill('对方完整呼号 *', 'JA1M501/P')
            await page.get_by_role('button', name='保存登记', exact=True).click()
            await expect(page.get_by_text('请填写有效的交换日期和时间（UTC），时间支持 HH:mm 或 HH:mm:ss。', exact=False)).to_be_visible()
            check('/eyeball/new' in page.url, 'incomplete registration remains in form with date/time error')
            await fill('我方完整呼号 *', '')
            await page.get_by_role('button', name='保存登记', exact=True).click()
            await expect(page.get_by_text('请填写我方完整呼号。', exact=False)).to_be_visible()
            check(True, 'blank own callsign is reported before submit')
            await fill('我方完整呼号 *', callsign + '/P')
            await fill('对方完整呼号 *', '')
            await page.get_by_role('button', name='保存登记', exact=True).click()
            await expect(page.get_by_text('请填写对方完整呼号。', exact=False)).to_be_visible()
            await fill('对方完整呼号 *', 'JA1M501/P')
            await fill('交换日期（UTC）*', '2026-10-25')
            await fill('交换时间（UTC）*', '23:50:15')
            await fill('地点（选填）', 'UI 初始交换地点')
            await fill('留言（选填）', 'UI 初始交换留言')
            before_inputs = [await page.get_by_label(label, exact=True).input_value() for label in ('交换日期（UTC）*','交换时间（UTC）*')]
            await page.get_by_role('button', name='本地时区', exact=True).click()
            after_inputs = [await page.get_by_label(label, exact=True).input_value() for label in ('交换日期（UTC）*','交换时间（UTC）*')]
            check(before_inputs == after_inputs == ['2026-10-25','23:50:15'], 'local display selection leaves UTC input date/time unchanged')
            await page.get_by_role('button', name='UTC', exact=True).click()
            async with page.expect_response(lambda r: r.request.method == 'POST' and r.url == BASE + own + '/eyeball-exchanges') as created:
                await page.get_by_role('button', name='保存登记', exact=True).click()
            fixture['exchange'] = await (await created.value).json()
            persist()
            exchange_id = fixture['exchange']['id']
            exchange_path = own + '/eyeball-exchanges/' + exchange_id
            await page.wait_for_url('**/eyeball/' + exchange_id + '?**')
            await expect(page.get_by_role('button', name='编辑登记', exact=True)).to_be_visible()
            check('source' in fixture['exchange'] and fixture['exchange']['source'] is None and fixture['exchange']['fields']['exchangeTime'] == '23:50:15', 'empty source is valid and required exchange facts save with seconds')
            check(call('GET', own + '/cardbatches/' + fixture['batch']['batchId'])['occupied'] == 0, 'registration does not occupy inventory')
            await shot('registration')
            exchange_before = call('GET', exchange_path)
            await page.get_by_role('button', name='选择或刷新可用卡款', exact=True).click()
            await page.get_by_role('button', name='M501 UI 兼用卡款 · ' + fixture['design']['cardDesignId'], exact=True).click()
            await page.get_by_role('button', name='M501 UI 共享批次 · 可用 6 张', exact=True).click()
            async with page.expect_response(lambda r: r.request.method == 'POST' and r.url == BASE + own + '/eyeball-cards') as created_card:
                await page.get_by_role('button', name='确认创建一张眼球卡', exact=True).click()
            fixture['card'] = await (await created_card.value).json()
            persist()
            card_id = fixture['card']['cardId']
            card_path = own + '/cards/' + card_id
            await page.wait_for_url('**/records/' + card_id + '?**')
            await expect(page.get_by_role('button', name='编辑卡片内容', exact=True)).to_be_enabled()
            await expect(page.get_by_text('线上眼球卡内容快照', exact=True)).to_be_visible()
            body = await page.locator('body').inner_text()
            check('UI 初始交换地点' in body and 'UI 初始交换留言' in body and '原始 QSO ID' not in body and '通联内容 ·' not in body, 'eye-card detail shows complete independent facts without QSO content')
            check(fixture['card']['type'] == 'EYEBALL_ONLINE' and fixture['card']['qsoSnapshots'] == [], 'eye creation returns eye type and empty QSO snapshots')
            await shot('eye-card')
            await page.get_by_role('button', name='编辑卡片内容', exact=True).click()
            await fill('留言（选填）', 'UI 卡片独立更正留言')
            await page.get_by_role('button', name='保存卡片更正', exact=True).click()
            await page.wait_for_url('**/records/' + card_id + '?**')
            await expect(page.get_by_text('UI 卡片独立更正留言', exact=True)).to_be_visible()
            card_changed = call('GET', card_path)
            source_unchanged = call('GET', exchange_path)
            check(source_unchanged['fields'] == exchange_before['fields'] and card_changed['eyeball']['fields']['message'] == 'UI 卡片独立更正留言', 'editing eye-card snapshot preserves source registration fields')
            await page.get_by_role('button', name='返回卡片记录', exact=True).click()
            await page.wait_for_url('**/qsl-cards/records?**')
            await page.get_by_role('button',name='查询卡片',exact=True).wait_for()
            await expect(page.locator('label').filter(has_text='卡片类型').locator('..')).to_contain_text('线上眼球卡')
            await expect(page.get_by_label('来源眼球登记 ID', exact=True)).to_have_value(exchange_id)
            query = parse_qs(urlsplit(page.url).query)
            check(query.get('type') == ['EYEBALL_ONLINE'] and query.get('exchangeId') == [exchange_id], 'type and source-registration filters survive detail/edit/list round trip')
            await page.get_by_role('link', name='查看详情', exact=True).click()
            await expect(page.get_by_role('button', name='编辑卡片内容', exact=True)).to_be_enabled()
            await page.goto(f'{BASE}/console/qsl-cards/eyeball/{exchange_id}?callsignId={fixture["instance"]["callsignId"]}')
            await page.get_by_role('button', name='编辑登记', exact=True).click()
            await fill('地点（选填）', 'UI 后续登记地点')
            await fill('留言（选填）', 'UI 后续登记留言')
            await page.get_by_role('button', name='保存登记', exact=True).click()
            await expect(page.get_by_text('UI 后续登记地点', exact=True)).to_be_visible()
            check(call('GET', card_path)['eyeball'] == card_changed['eyeball'], 'editing source location/message preserves already-created card snapshot')
            stored_before_switch = call('GET', exchange_path)
            await page.get_by_role('button', name='本地时区', exact=True).click()
            await expect(page.get_by_text('2026-10-26 07:50:15 UTC+08:00', exact=True)).to_be_visible()
            await page.get_by_role('button', name='UTC', exact=True).click()
            await expect(page.get_by_text(re.compile(r'^2026-10-25 23:50:15 UTC(?:\+00:00)?$'))).to_be_visible()
            check(call('GET', exchange_path)['fields'] == stored_before_switch['fields'], 'UTC/local display converts cross-day correctly without storage changes')
            await page.goto(f'{BASE}/console/qsl-cards/records/{card_id}?callsignId={fixture["instance"]["callsignId"]}')
            await page.get_by_role('button', name='确认完成制卡', exact=True).click()
            await page.locator('label').filter(has_text='实际制作方式').locator('..').locator('input').click()
            await page.get_by_text('手写', exact=True).click()
            await page.get_by_role('button', name='已制作，确认完成', exact=True).click()
            await expect(page.get_by_role('button', name='打包此卡片', exact=True)).to_be_enabled()
            check(call('GET', card_path)['stage'] == 'MADE', 'eye card completes production through actual method confirmation')
            await page.get_by_role('button', name='打包此卡片', exact=True).click()
            await expect(page.get_by_label(re.compile(r'^最终接收主呼号(?: \*)?$'))).to_have_value('JA1M501')
            await expect(page.get_by_label(re.compile(r'^通信地址(?: \*)?$'))).to_have_value('')
            await expect(page.get_by_label(re.compile(r'^收件人(?: \*)?$'))).to_have_value('')
            check(True, 'packing suggests counterpart main callsign while recipient/address remain manual and exclude location/message')
            await shot('packing')
            await page.goto(f'{BASE}/console/qsl-cards/stock/{fixture["design"]["cardDesignId"]}?callsignId={fixture["instance"]["callsignId"]}')
            await expect(page.get_by_text('占用（QSL / 线上眼球 / 合计）', exact=True)).to_be_visible()
            await page.get_by_text('占用（QSL / 线上眼球 / 合计）', exact=True).scroll_into_view_if_needed()
            await shot('stock')
            stock = call('GET', own + '/cardbatches/' + fixture['batch']['batchId'])
            check(stock['qslOccupied'] == 0 and stock['onlineEyeballOccupied'] == 1 and stock['occupied'] == 1 and stock['available'] == 5, 'shared stock UI exposes QSL/online-eye split and server derives one occupied card')
            check(not errors, 'no browser exceptions or plugin HTTP errors during the flow')
            fixture['complete'] = True
            fixture['finalExchange'] = call('GET', exchange_path)
            fixture['finalCard'] = call('GET', card_path)
            fixture['finalBatch'] = stock
            persist()
            await browser.close()
    except Exception as error:
        report['failure'] = str(error)
        checks.append({'check': 'complete desktop flow', 'passed': False})
        print('FAIL: ' + str(error), flush=True)
    finally:
        report['passed'] = fixture['complete'] and all(c['passed'] for c in checks)
        report['at'] = datetime.now(timezone.utc).isoformat()
        report['fixture'] = private.name
        write_json(output, report)
    return 0 if report['passed'] else 1


if __name__ == '__main__':
    sys.stdout.reconfigure(encoding='utf-8')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--run', default=datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S'))
    parser.add_argument('--expected-version', default='3.0.0-m5.1.1')
    args = parser.parse_args()
    raise SystemExit(asyncio.run(main(args.run, args.expected_version)))
