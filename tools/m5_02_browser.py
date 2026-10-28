"""M5-02 isolated desktop UI checks for the final ordinary Halo package.

Uses independent headless Edge, a fresh BI1M502UI instance, and synthetic data.
Only setup uses HTTP writes; exchange/card/handover/note actions use real UI.
Credentials and full fixture snapshots stay in .dev. Public reports contain
labels/statuses and screenshots only. Existing runs are never overwritten.
Run only after the root agent reports the final 8091 package READY.
"""
import argparse
import asyncio
from datetime import datetime, timezone
import http.cookiejar
import json
from pathlib import Path
import re
import sys
import uuid
from urllib.parse import parse_qs, urlsplit

from playwright.async_api import async_playwright, expect
from m0_smoke import API, BASE, ROOT, STATE, request, session


def write_json(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + '\n', encoding='utf-8', newline='\n')


async def main(run, expected_version):
    private = ROOT / '.dev' / f'm5-02-browser-{run}.json'
    output = ROOT / 'docs/delivery/evidence' / f'm5-02-browser-{run}.json'
    assert not private.exists() and not output.exists(), 'Choose a new run; earlier fixtures are immutable'
    fixture = {'run': run, 'complete': False, 'cards': []}
    checks, errors, mutations, requests = [], [], [], []
    response_tasks = set()
    report = {'run': run, 'at': datetime.now(timezone.utc).isoformat(),
              'browser': 'independent headless Edge', 'viewport': '1440x1100',
              'scope': 'M5-02 desktop only; no backend narrow-screen acceptance',
              'checks': checks, 'errors': errors, 'screenshots': []}
    stage = 'initialization'
    admin = json.loads(STATE.read_text(encoding='utf-8'))['admin']
    own = None
    page = None
    browser = None

    def persist():
        write_json(private, fixture)

    def check(condition, label):
        checks.append({'check': label, 'passed': bool(condition)})
        if not condition:
            raise AssertionError(label)
        print('PASS: ' + label, flush=True)

    def call(method, path, body=None):
        if method != 'GET':
            assert path == API + '/instances' or (own and path.startswith(own + '/')), 'foreign setup write refused'
        status, value = request(method, path, body, user=admin)
        if status not in (200, 201):
            raise AssertionError(f'HTTP setup/readback failed: {method} status {status}')
        return value

    try:
        session(admin)
        report['pluginVersion'] = call('GET', '/apis/plugin.halo.run/v1alpha1/plugins/qsl-management')['spec']['version']
        check(report['pluginVersion'] == expected_version, 'installed final ordinary plugin version matches requested desktop target')
        stage = 'fresh isolated UI fixture setup'
        callsign = 'BI1M502UI' + run[-6:]
        fixture['instance'] = call('POST', API + '/instances', {'requestId': str(uuid.uuid4()), 'callsign': callsign})
        own = API + '/instances/' + fixture['instance']['callsignId']
        persist()
        fixture['design'] = call('POST', own + '/carddesigns', {'requestId': str(uuid.uuid4()),
            'name': 'M502 UI 兼用卡款', 'purpose': 'BOTH', 'qsoCapacity': 2, 'enabled': True})
        fixture['batch'] = call('POST', own + '/cardbatches', {'requestId': str(uuid.uuid4()),
            'cardDesignId': fixture['design']['cardDesignId'], 'name': 'M502 UI 共享批次',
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
            page.on('pageerror', lambda error: errors.append({'kind': 'pageerror', 'message': str(error)}))
            async def record_error_response(response):
                entry = {'kind':'http','status':response.status,'path':urlsplit(response.url).path}
                errors.append(entry)
                try:
                    payload = await response.json()
                    fixture.setdefault('httpFailures',[]).append({**entry,'response':payload})
                except Exception:
                    fixture.setdefault('httpFailures',[]).append({**entry,'bodyUnavailable':True})
                persist()

            def response_event(response):
                if API in response.url and response.status >= 400:
                    task=asyncio.create_task(record_error_response(response))
                    response_tasks.add(task)
                    task.add_done_callback(response_tasks.discard)

            page.on('response', response_event)

            async def restrict_writes(route):
                req = route.request
                path = urlsplit(req.url).path
                requests.append({'method': req.method, 'path': path, 'query':parse_qs(urlsplit(req.url).query,keep_blank_values=True)})
                if req.method not in ('GET', 'HEAD'):
                    mutations.append({'method': req.method, 'path': path})
                    fixture.setdefault('uiMutations',[]).append({'method':req.method,'path':path,'body':req.post_data_json})
                    persist()
                    if not path.startswith(own + '/'):
                        errors.append({'kind': 'foreign-ui-write-refused'})
                        await route.abort()
                        return
                await route.continue_()

            await page.route('**/apis/console.api.qsl.halo.run/v1alpha1/**', restrict_writes)

            def button(label):
                return page.get_by_role('button', name=label, exact=True)

            def select_wrapper(label):
                return page.locator('label').filter(has_text=re.compile('^' + re.escape(label) + '$')).locator('..')

            async def choose(label, option):
                await select_wrapper(label).locator('input').click()
                menu = page.locator('.v-popper__popper--shown').last
                await expect(menu).to_be_visible()
                await menu.get_by_text(option, exact=True).click()

            async def fill(label, value):
                await page.get_by_label(label, exact=True).fill(value)

            async def shot(label):
                target = output.with_name(output.stem + '-' + label + '.png')
                await page.screenshot(path=str(target), full_page=True)
                report['screenshots'].append(str(target.relative_to(ROOT)).replace('\\', '/'))

            async def read_response(method, path, click):
                async with page.expect_response(lambda response: response.request.method == method and urlsplit(response.url).path == path) as pending:
                    await click()
                response = await pending.value
                if response.status not in (200, 201):
                    raise AssertionError('UI write returned a non-success status')
                return await response.json()

            async def goto_registry():
                await page.goto(f'{BASE}/console/qsl-cards/eyeball/{fixture["exchange"]["id"]}?callsignId={fixture["instance"]["callsignId"]}')
                await expect(button('编辑登记')).to_be_enabled()

            async def goto_card(card_id):
                await page.goto(f'{BASE}/console/qsl-cards/records/{card_id}?callsignId={fixture["instance"]["callsignId"]}&type=EYEBALL_OFFLINE&exchangeId={fixture["exchange"]["id"]}')
                await page.get_by_text('这张卡的面交事实', exact=True).wait_for()

            async def create_card():
                await goto_registry()
                await button('选择或刷新可用卡款').click()
                await button('M502 UI 兼用卡款 · ' + fixture['design']['cardDesignId']).click()
                available = call('GET', own + '/cardbatches/' + fixture['batch']['batchId'])['available']
                await button(f'M502 UI 共享批次 · 可用 {available} 张').click()
                result = await read_response('POST', own + '/eyeball-cards', button('确认创建一张眼球卡').click)
                fixture['cards'].append(result)
                persist()
                await page.wait_for_url('**/records/' + result['cardId'] + '?**')
                await expect(button('编辑卡片内容')).to_be_enabled()
                return result

            async def complete_card(card_id):
                await expect(button('确认完成制卡')).to_be_enabled()
                await button('确认完成制卡').click()
                await choose('实际制作方式 *', '手写')
                await read_response('POST', own + '/cards/' + card_id + '/complete', button('已制作，确认完成').click)
                await expect(button('确认已面交')).to_be_enabled()

            try:
                stage = 'offline registration required facts and fixed kind'
                await page.goto(f'{BASE}/console/qsl-cards/eyeball/new?callsignId={fixture["instance"]["callsignId"]}')
                await expect(select_wrapper('交换类型 *')).to_contain_text('线上眼球')
                check(True, 'new registration preserves ONLINE as the initial selection')
                await choose('交换类型 *', '线下眼球')
                await expect(select_wrapper('我方历史给卡声明')).to_contain_text('未知')
                await expect(select_wrapper('对方给卡事实')).to_contain_text('未知')
                check(True, 'offline registration defaults both independent giving facts to UNKNOWN')
                before_invalid = len(mutations)
                await fill('对方完整呼号 *', 'JA1M502/P')
                await button('保存登记').click()
                await expect(page.get_by_text('请填写交换场合名称。', exact=False)).to_be_visible()
                await expect(page.get_by_text('请填写有效的交换日期和时间（UTC）', exact=False)).to_be_visible()
                await fill('我方完整呼号 *', '')
                await button('保存登记').click()
                await expect(page.get_by_text('请填写我方完整呼号。', exact=False)).to_be_visible()
                await fill('我方完整呼号 *', callsign + '/P')
                await fill('对方完整呼号 *', '')
                await button('保存登记').click()
                await expect(page.get_by_text('请填写对方完整呼号。', exact=False)).to_be_visible()
                check(len(mutations) == before_invalid, 'occasion, both full callsigns and UTC date/time are required before registration writes')
                await fill('对方完整呼号 *', 'JA1M502/P')
                await fill('交换场合名称 *', 'M502 桌面初始场合')
                await fill('交换日期（UTC）*', '2026-10-25')
                await fill('交换时间（UTC）*', '23:50:15')
                await fill('地点（选填）', 'M502 桌面交换地点')
                await fill('留言（选填）', 'M502 桌面卡面留言')
                await fill('登记备注（仅后台，选填）', 'M502 仅后台核对备注')
                check(await page.get_by_label('线上交换来源说明（选填）', exact=True).count() == 0, 'offline form excludes the ONLINE source field')
                fixture['exchange'] = await read_response('POST', own + '/eyeball-exchanges', button('保存登记').click)
                persist()
                exchange_id = fixture['exchange']['id']
                exchange_path = own + '/eyeball-exchanges/' + exchange_id
                await page.wait_for_url('**/eyeball/' + exchange_id + '?**')
                await expect(button('编辑登记')).to_be_enabled()
                check(fixture['exchange']['kind'] == 'OFFLINE' and fixture['exchange']['offline']['ownGiving'] == 'UNKNOWN'
                      and fixture['exchange']['offline']['partnerGiving'] == 'UNKNOWN'
                      and fixture['exchange']['source'] is None, 'saved offline declaration remains separate with empty online source')
                await button('编辑登记').click()
                check(await page.locator('label').filter(has_text=re.compile(r'^交换类型 \*$')).count() == 0,
                      'existing registration has no kind conversion control')
                await goto_registry()
                await shot('registration')
                check(not any(item['path'] == own + '/cards/eyeball-summary' and not item['query'].get('exchangeId',[None])[0] for item in requests),
                      'newly saved registration summary never requests an empty exchange ID')
                check(call('GET', own + '/cardbatches/' + fixture['batch']['batchId'])['occupied'] == 0,
                      'offline registration and giving declarations do not occupy inventory')

                stage = 'two physical cards and independent occasion snapshots'
                first = await create_card()
                second = await create_card()
                check(first['cardId'] != second['cardId'] and all(card['type'] == 'EYEBALL_OFFLINE'
                      and card['eyeball']['kind'] == 'OFFLINE' and card['eyeball']['occasion'] == 'M502 桌面初始场合'
                      and card['handover']['status'] == 'NOT_HANDED_OVER' for card in fixture['cards']),
                      'one source creates two distinct offline cards with independent initial snapshots and NOT_HANDED_OVER status')
                check('M502 仅后台核对备注' not in await page.locator('body').inner_text(),
                      'registration-only note is absent from the card view')
                first_path = own + '/cards/' + first['cardId']
                second_path = own + '/cards/' + second['cardId']
                await goto_registry()
                await button('编辑登记').click()
                await fill('交换场合名称 *', 'M502 登记后续场合')
                await read_response('PUT', exchange_path, button('保存登记').click)
                await expect(button('编辑登记')).to_be_enabled()
                check(call('GET', first_path)['eyeball']['occasion'] == 'M502 桌面初始场合'
                      and call('GET', second_path)['eyeball']['occasion'] == 'M502 桌面初始场合',
                      'editing source occasion leaves both existing card snapshots unchanged')
                await goto_card(first['cardId'])
                await expect(button('编辑卡片内容')).to_be_enabled()
                await button('编辑卡片内容').click()
                await fill('交换场合名称 *', 'M502 第一卡独立场合')
                await read_response('PUT', first_path + '/eyeball', button('保存卡片更正').click)
                await page.wait_for_url('**/records/' + first['cardId'] + '?**')
                await expect(page.get_by_text('M502 第一卡独立场合', exact=True)).to_be_visible()
                check(call('GET', exchange_path)['offline']['occasion'] == 'M502 登记后续场合'
                      and call('GET', second_path)['eyeball']['occasion'] == 'M502 桌面初始场合',
                      'editing one card occasion preserves source and the other card snapshot')

                stage = 'real production, actual UTC handover and frozen card content'
                await complete_card(first['cardId'])
                await button('确认已面交').click()
                await expect(page.get_by_label('实际面交日期（UTC）*', exact=True)).to_have_value('2026-10-25')
                await expect(page.get_by_label('实际面交时间（UTC）*', exact=True)).to_have_value('23:50:15')
                check(True, 'actual handover UTC input initially uses the independent card exchange time')
                await fill('实际面交日期（UTC）*', '2026-10-26')
                await fill('实际面交时间（UTC）*', '')
                before_invalid = len(mutations)
                await button('保存确认已面交').click()
                await expect(page.get_by_text('请填写有效的实际面交日期和时间（UTC）', exact=False)).to_be_visible()
                check(len(mutations) == before_invalid, 'actual handover time remains required before confirmation write')
                await fill('实际面交时间（UTC）*', '01:02:03')
                await read_response('POST', first_path + '/handover', button('保存确认已面交').click)
                await page.get_by_text('已面交，交付事实已冻结', exact=True).wait_for()
                await expect(button('编辑独立说明')).to_be_enabled()
                handed = call('GET', first_path)
                check(handed['handover']['status'] == 'HANDED_OVER' and handed['handover']['date'] == '2026-10-26'
                      and handed['handover']['time'] == '01:02:03' and handed['handover']['actor'] and handed['handover']['at'],
                      'actual UTC date/time and separate recording actor/time persist on the handed card')
                check(all([await button(label).count() == 0 for label in
                          ('编辑卡片内容', '退回制卡', '退回创建阶段', '释放卡片', '打包此卡片')]),
                      'handed card exposes no edit, return, release or parcel action')
                await button('编辑独立说明').click()
                await fill('独立说明', 'M502 面交后的独立说明')
                await read_response('PUT', first_path + '/note', button('保存说明').click)
                await expect(page.get_by_text('M502 面交后的独立说明', exact=True)).to_be_visible()
                check(call('GET', first_path)['eyeball'] == handed['eyeball'],
                      'handed card still accepts independent notes without changing frozen content')
                await shot('handed-card')

                stage = 'unknown verification and subsequent normal production'
                await goto_card(second['cardId'])
                await expect(button('面交状态标为未知')).to_be_enabled()
                await button('面交状态标为未知').click()
                await read_response('POST', second_path + '/handover', button('保存面交状态标为未知').click)
                await page.get_by_text('请先核实这张卡的交付事实', exact=True).wait_for()
                await expect(button('核实为未面交')).to_be_enabled()
                check(call('GET', second_path)['handover']['status'] == 'UNKNOWN'
                      and await button('编辑卡片内容').count() == 0 and await button('释放卡片').count() == 0,
                      'UNKNOWN pauses card editing and release while keeping explicit verification')
                await shot('unknown-card')
                await button('核实为未面交').click()
                await read_response('POST', second_path + '/handover', button('保存核实为未面交').click)
                await expect(button('编辑卡片内容')).to_be_enabled()
                check(call('GET', second_path)['handover']['status'] == 'NOT_HANDED_OVER',
                      'verification restores NOT_HANDED_OVER and normal allowed card editing')
                await complete_card(second['cardId'])
                check(call('GET', second_path)['stage'] == 'MADE'
                      and call('GET', second_path)['handover']['status'] == 'NOT_HANDED_OVER',
                      'verified second card completes production without claiming it was handed over')

                stage = 'partial source summary, independent declaration and list filters'
                await goto_registry()
                await page.get_by_text('我方具体卡片面交汇总', exact=True).wait_for()
                summary = call('GET', own + '/cards/eyeball-summary?exchangeId=' + exchange_id)
                check(summary['unreleased'] == 2 and summary['handedOver'] == 1 and summary['notHandedOver'] == 1
                      and summary['unknown'] == 0 and summary['released'] == 0,
                      'registration summary counts one handed and one not handed instead of treating all cards as handed')
                await button('编辑登记').click()
                await choose('我方历史给卡声明', '未给')
                await read_response('PUT', exchange_path, button('保存登记').click)
                await page.get_by_text('历史声明与具体卡片事实需要核对', exact=True).wait_for()
                current_source = call('GET', exchange_path)
                check(current_source['offline']['ownGiving'] == 'NOT_GIVEN'
                      and current_source['offline']['partnerGiving'] == 'UNKNOWN'
                      and call('GET', own + '/cards/eyeball-summary?exchangeId=' + exchange_id) == summary,
                      'historical declaration conflict is visible without overwriting per-card counts or counterpart giving fact')
                await shot('partial-summary')
                await button('查看此登记的卡片').click()
                await page.wait_for_url('**/qsl-cards/records?**')
                await button('查询卡片').wait_for()
                await expect(select_wrapper('卡片类型')).to_contain_text('线下眼球卡')
                await expect(page.get_by_label('来源眼球登记 ID', exact=True)).to_have_value(exchange_id)
                await choose('交付状态', '已面交')
                async with page.expect_response(lambda r: r.request.method == 'GET' and urlsplit(r.url).path == own + '/cards'
                                                and parse_qs(urlsplit(r.url).query).get('delivery') == ['HANDED_OVER']) as filtered:
                    await button('查询卡片').click()
                only_handed = await (await filtered.value).json()
                check([item['cardId'] for item in only_handed['items']] == [first['cardId']],
                      'real type/source/delivery filtering selects only the handed offline card')
                await choose('交付状态', '待面交')
                async with page.expect_response(lambda r: r.request.method == 'GET' and urlsplit(r.url).path == own + '/cards'
                                                and parse_qs(urlsplit(r.url).query).get('delivery') == ['OFFLINE_PENDING']) as filtered:
                    await button('查询卡片').click()
                only_waiting = await (await filtered.value).json()
                check([item['cardId'] for item in only_waiting['items']] == [second['cardId']],
                      'pending handover filtering keeps the separate second card')
                await shot('card-filters')

                stage = 'exchange kind filter, legacy ONLINE selection and three-part stock'
                await page.goto(f'{BASE}/console/qsl-cards/eyeball?callsignId={fixture["instance"]["callsignId"]}')
                await choose('交换类型', '线下眼球')
                await button('筛选登记').click()
                await expect(page.get_by_role('link', name='查看与建卡', exact=True)).to_be_visible()
                check(parse_qs(urlsplit(page.url).query).get('kind') == ['OFFLINE'],
                      'exchange list kind filter is selected through the actual UI')
                await button('新增登记').click()
                await expect(select_wrapper('交换类型 *')).to_contain_text('线上眼球')
                await choose('交换类型 *', '线下眼球')
                await choose('交换类型 *', '线上眼球')
                await expect(page.get_by_label('线上交换来源说明（选填）', exact=True)).to_be_visible()
                check(await page.get_by_label('交换场合名称 *', exact=True).count() == 0,
                      'existing ONLINE entry remains selectable with its source field and without offline occasion')
                await page.goto(f'{BASE}/console/qsl-cards/stock/{fixture["design"]["cardDesignId"]}?callsignId={fixture["instance"]["callsignId"]}')
                await page.get_by_text('占用（QSL / 线上眼球 / 线下眼球 / 合计）', exact=True).wait_for()
                stock = call('GET', own + '/cardbatches/' + fixture['batch']['batchId'])
                check(stock['qslOccupied'] == 0 and stock['onlineEyeballOccupied'] == 0
                      and stock['offlineEyeballOccupied'] == 2 and stock['occupied'] == 2 and stock['available'] == 4,
                      'shared inventory shows QSL/online/offline split and counts each physical card once through handover')
                await shot('stock')
                check(not any(item['path'].endswith('/delivery') for item in requests),
                      'offline card details do not query the parcel delivery endpoint')
                check(not errors, 'desktop flow has no page exceptions or unintended plugin HTTP errors')
                fixture['finalExchange'] = call('GET', exchange_path)
                fixture['finalCards'] = [call('GET', first_path), call('GET', second_path)]
                fixture['finalSummary'] = summary
                fixture['finalBatch'] = stock
                fixture['complete'] = True
                persist()
            except Exception as error:
                fixture['failure'] = {'stage': stage, 'kind': type(error).__name__, 'message': str(error), 'url': page.url}
                persist()
                report['failure'] = {'stage': stage, 'kind': type(error).__name__}
                try:
                    await shot('failure')
                    (private.with_suffix('.failure.html')).write_text(await page.content(), encoding='utf-8', newline='\n')
                except Exception:
                    report['failureScreenshotUnavailable'] = True
                print('FAIL: ' + stage + ' (' + type(error).__name__ + ')', flush=True)
            finally:
                if response_tasks:
                    await asyncio.gather(*list(response_tasks),return_exceptions=True)
                await browser.close()
    except Exception as error:
        fixture['failure'] = {'stage': stage, 'kind': type(error).__name__, 'message': str(error)}
        persist()
        report['failure'] = {'stage': stage, 'kind': type(error).__name__}
        print('FAIL: ' + stage + ' (' + type(error).__name__ + ')', flush=True)
    report['passed'] = fixture['complete'] and not errors and all(item['passed'] for item in checks)
    report['testCount'] = len(checks)
    report['finishedAt'] = datetime.now(timezone.utc).isoformat()
    write_json(output, report)
    print('REPORT: ' + str(output.relative_to(ROOT)), flush=True)
    return 0 if report['passed'] else 1


if __name__ == '__main__':
    sys.stdout.reconfigure(encoding='utf-8')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--run', default=datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S'))
    parser.add_argument('--expected-version', default='3.0.0-m5.2.1')
    args = parser.parse_args()
    raise SystemExit(asyncio.run(main(args.run, args.expected_version)))
