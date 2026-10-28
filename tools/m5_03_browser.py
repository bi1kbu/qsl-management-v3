"""M5-03 administrator desktop UI checks against an isolated final Halo 8091.

Fresh instances, native UC synthetic images and stock are HTTP setup only.
Received-item creation/edit/type/image/soft-delete/filter actions use actual UI.
No existing fixture, user tab or inventory business is modified. Private inputs
and diagnostics stay in .dev; public evidence contains labels and screenshots.
Execute only after root reports the expected ordinary package READY.
"""
import argparse
import asyncio
from datetime import datetime, timezone
import http.cookiejar
import json
from pathlib import Path
import re
import struct
import sys
import uuid
from urllib.parse import parse_qs, urlsplit
import zlib

from playwright.async_api import async_playwright, expect
from m0_smoke import API, BASE, ROOT, STATE, request, session


def write_json(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + '\n', encoding='utf-8', newline='\n')


def png_bytes(color):
    def chunk(kind, data):
        return struct.pack('>I', len(data)) + kind + data + struct.pack('>I', zlib.crc32(kind + data))
    width, height = 320, 180
    rows = b''.join(b'\x00' + bytes(color) * width for _ in range(height))
    return b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', struct.pack('>IIBBBBB', width, height, 8, 2, 0, 0, 0)) + chunk(b'IDAT', zlib.compress(rows)) + chunk(b'IEND', b'')


async def main(run, expected_version):
    private = ROOT / '.dev' / f'm5-03-browser-{run}.json'
    output = ROOT / 'docs/delivery/evidence' / f'm5-03-browser-{run}.json'
    assert not private.exists() and not output.exists(), 'Use a fresh run; existing fixtures stay immutable'
    fixture = {'run': run, 'complete': False, 'items': {}, 'attachments': []}
    checks, errors, requests, mutations = [], [], [], []
    response_tasks = set()
    report = {'run': run, 'at': datetime.now(timezone.utc).isoformat(), 'browser': 'independent headless Edge',
              'viewport': '1440x1100', 'scope': 'administrator desktop received-items only; excludes backend narrow-screen and other-account browser acceptance',
              'checks': checks, 'errors': errors, 'screenshots': []}
    admin = json.loads(STATE.read_text(encoding='utf-8'))['admin']
    own = None
    stage = 'initialization'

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
            raise AssertionError(f'HTTP setup/readback status {status}')
        return value

    def upload(label, color):
        boundary = 'qsl-m503-' + uuid.uuid4().hex
        filename = f'm503-ui-{label}-{run}.png'
        data = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{filename}"\r\nContent-Type: image/png\r\n\r\n').encode('ascii') + png_bytes(color) + f'\r\n--{boundary}--\r\n'.encode('ascii')
        status, value = request('POST', '/apis/uc.api.storage.halo.run/v1alpha1/attachments/-/upload', data, user=admin, content_type='multipart/form-data; boundary=' + boundary)
        if status != 200:
            raise AssertionError('native UC synthetic image setup failed')
        fixture['attachments'].append(value)
        persist()
        return value

    try:
        session(admin)
        report['pluginVersion'] = call('GET', '/apis/plugin.halo.run/v1alpha1/plugins/qsl-management')['spec']['version']
        check(report['pluginVersion'] == expected_version, 'installed ordinary package matches the requested final browser target')
        stage = 'isolated instances and native images setup'
        fixture['instance'] = call('POST', API + '/instances', {'requestId': str(uuid.uuid4()), 'callsign': 'BI1M503UI' + run[-6:]})
        own = API + '/instances/' + fixture['instance']['callsignId']
        fixture['otherInstance'] = call('POST', API + '/instances', {'requestId': str(uuid.uuid4()), 'callsign': 'BI1M503SW' + run[-6:]})
        fixture['design'] = call('POST', own + '/carddesigns', {'requestId': str(uuid.uuid4()), 'name': 'M503 UI 库存对照', 'purpose': 'BOTH', 'qsoCapacity': 1, 'enabled': True})
        fixture['batch'] = call('POST', own + '/cardbatches', {'requestId': str(uuid.uuid4()), 'cardDesignId': fixture['design']['cardDesignId'], 'name': 'M503 UI 未占用批次', 'totalQuantity': 5, 'initialAvailable': 5})
        persist()
        first_image = upload('front', (60, 110, 180))
        second_image = upload('back', (150, 85, 55))
        replacement = upload('other', (65, 145, 100))
        jar = http.cookiejar.LWPCookieJar(str(ROOT / '.dev' / (admin['name'] + '.cookies')))
        jar.load(ignore_discard=True)
        async with async_playwright() as playwright:
            browser = await playwright.chromium.launch(channel='msedge', headless=True)
            context = await browser.new_context(viewport={'width': 1440, 'height': 1100}, locale='zh-CN', timezone_id='Asia/Shanghai')
            await context.add_cookies([{'name': c.name, 'value': c.value, 'domain': c.domain, 'path': c.path, 'secure': c.secure} for c in jar])
            page = await context.new_page()
            page.set_default_timeout(20000)
            expect.set_options(timeout=20000)
            page.on('pageerror', lambda error: errors.append({'kind': 'pageerror', 'message': str(error)}))

            async def record_error(response):
                entry = {'kind': 'http', 'status': response.status, 'path': urlsplit(response.url).path}
                errors.append(entry)
                try:
                    payload = await response.json()
                    fixture.setdefault('httpFailures', []).append({**entry, 'response': payload})
                except Exception:
                    fixture.setdefault('httpFailures', []).append({**entry, 'bodyUnavailable': True})
                persist()

            def response_event(response):
                if API in response.url and response.status >= 400:
                    task = asyncio.create_task(record_error(response))
                    response_tasks.add(task)
                    task.add_done_callback(response_tasks.discard)

            page.on('response', response_event)

            async def guard(route):
                req = route.request
                path = urlsplit(req.url).path
                requests.append({'method': req.method, 'path': path, 'query': parse_qs(urlsplit(req.url).query)})
                if req.method not in ('GET', 'HEAD'):
                    mutations.append({'method': req.method, 'path': path})
                    fixture.setdefault('uiMutations', []).append({'method': req.method, 'path': path, 'body': req.post_data_json})
                    persist()
                    if not (path == own + '/received-items' or path.startswith(own + '/received-items/')):
                        errors.append({'kind': 'non-received-ui-write-refused'})
                        await route.abort()
                        return
                await route.continue_()

            await page.route('**/apis/console.api.qsl.halo.run/v1alpha1/**', guard)

            def button(label):
                return page.get_by_role('button', name=label, exact=True)

            def select(label):
                return page.locator('label').filter(has_text=re.compile('^' + re.escape(label) + '$')).locator('..')

            async def choose(label, option):
                await select(label).locator('input').click()
                menu = page.locator('.v-popper__popper--shown').last
                await expect(menu).to_be_visible()
                await menu.get_by_text(option, exact=True).click()

            async def fill(label, value):
                await page.get_by_label(label, exact=True).fill(value)

            async def action(method, path, click):
                async with page.expect_response(lambda r: r.request.method == method and urlsplit(r.url).path == path) as pending:
                    await click()
                response = await pending.value
                if response.status not in (200, 201):
                    raise AssertionError('received-item UI write returned non-success')
                return await response.json()

            async def shot(label):
                target = output.with_name(output.stem + '-' + label + '.png')
                await page.screenshot(path=str(target), full_page=True)
                report['screenshots'].append(str(target.relative_to(ROOT)).replace('\\', '/'))

            async def new_item():
                await page.goto(f'{BASE}/console/qsl-cards/received/new?callsignId={fixture["instance"]["callsignId"]}')
                await page.get_by_label('收到日期（UTC）*', exact=True).wait_for()

            async def goto_item(item):
                await page.goto(f'{BASE}/console/qsl-cards/received/{item["id"]}?callsignId={fixture["instance"]["callsignId"]}')
                await expect(button('更正实物资料')).to_be_enabled()

            async def add_image(image):
                await button('添加本人图片').click()
                await page.get_by_role('radio', name=image['spec']['displayName'], exact=True).check()
                await button('使用这张图片').click()

            async def create(label):
                value = await action('POST', own + '/received-items', button('保存收到实物').click)
                fixture['items'][label] = value
                persist()
                await page.wait_for_url('**/received/' + value['id'] + '?**')
                await expect(button('更正实物资料')).to_be_enabled()
                return value

            async def query_list(expected_query):
                async with page.expect_response(lambda r: r.request.method == 'GET' and urlsplit(r.url).path == own + '/received-items'
                    and all(parse_qs(urlsplit(r.url).query).get(k) == [v] for k, v in expected_query.items())) as pending:
                    await button('查询收到实物').click()
                return await (await pending.value).json()

            try:
                stage = 'required facts, date-only time display and multiple images'
                await new_item()
                before = len(mutations)
                await button('保存收到实物').click()
                await expect(page.get_by_text('请填写对方完整呼号。', exact=False)).to_be_visible()
                await expect(page.get_by_text('请填写有效的收到日期', exact=False)).to_be_visible()
                check(len(mutations) == before, 'QSL requires counterpart full callsign and a real received date before writing')
                await fill('对方完整呼号 *', 'JA1M503/P')
                await fill('收到日期（UTC）*', '2026-01-01')
                await fill('备注（选填）', 'M503 QSL 桌面登记')
                await button('本地时区').click()
                await expect(page.get_by_label('收到日期（UTC）*', exact=True)).to_have_value('2026-01-01')
                check(await page.locator('input[type="time"]').count() == 0, 'received date remains unchanged under local display and has no time input')
                await button('UTC').click()
                await add_image(first_image)
                await choose('图片 1 正反面', '正面')
                await fill('图片 1 用途（选填）', '正面扫描')
                await add_image(second_image)
                await choose('图片 2 正反面', '反面')
                await fill('图片 2 用途（选填）', '反面扫描')
                qsl = await create('qsl')
                check(qsl['number'] == 'R-000001' and qsl['fields']['receivedDate'] == '2026-01-01'
                      and 'receivedTime' not in qsl['fields'], 'first item has server-assigned fixed number and only the unchanged UTC date')
                check([image['reference']['side'] for image in qsl['images']] == ['FRONT', 'BACK']
                      and len(qsl['images']) == 2 and not qsl['imageHistory'], 'multiple current images retain their independent side and purpose')
                await shot('qsl-images')
                await button('本地时区').click()
                await expect(page.get_by_text('2026-01-01', exact=True)).to_be_visible()
                check(call('GET', own + '/received-items/' + qsl['id'])['fields']['receivedDate'] == '2026-01-01', 'date-only detail display never shifts the stored calendar date')
                await button('UTC').click()

                stage = 'three independent received-item kinds'
                await new_item()
                await choose('实物类型 *', '眼球卡')
                await fill('对方完整呼号 *', 'JA1EYE/P')
                await fill('收到日期（UTC）*', '2026-02-01')
                eye = await create('eyeball')
                await new_item()
                await choose('实物类型 *', '其他纪念物')
                await fill('收到日期（UTC）*', '2026-03-01')
                other = await create('other')
                check(eye['fields']['kind'] == 'EYEBALL' and other['fields']['kind'] == 'OTHER'
                      and other['fields']['call'] is None and other['fields']['name'] is None,
                      'QSL, eye and other objects are independently registered; other permits unknown callsign and name')
                check([fixture['items'][kind]['number'] for kind in ('qsl', 'eyeball', 'other')] == ['R-000001', 'R-000002', 'R-000003'], 'separate physical receipts receive independent instance-local immutable numbers')
                await button('返回已收卡片').click()
                await button('查询收到实物').wait_for()
                await expect(page.get_by_text('R-000001', exact=True)).to_be_visible()
                await shot('three-kinds')

                stage = 'image replacement/removal and read-only retained history'
                await goto_item(qsl)
                await button('更正实物资料').click()
                await button('替换图片').nth(0).click()
                await page.get_by_role('radio', name=replacement['spec']['displayName'], exact=True).check()
                await button('使用这张图片').click()
                await choose('图片 1 正反面', '其他')
                await fill('图片 1 用途（选填）', '补充扫描')
                await button('移出当前图片').nth(1).click()
                updated = await action('PUT', own + '/received-items/' + qsl['id'], button('保存实物更正').click)
                fixture['items']['qslUpdated'] = updated
                persist()
                await expect(page.get_by_text('历史图片引用（只读）', exact=True)).to_be_visible()
                check(updated['number'] == qsl['number'] and len(updated['images']) == 1
                      and updated['images'][0]['reference']['attachmentName'] == replacement['metadata']['name']
                      and updated['images'][0]['reference']['side'] == 'OTHER'
                      and updated['images'][0]['reference']['purpose'] == '补充扫描', 'current-image replacement and side/purpose updates keep the physical-item number')
                history_names = {image['reference']['attachmentName'] for image in updated['imageHistory']}
                check(history_names == {first_image['metadata']['name'], second_image['metadata']['name']}, 'removed/replaced references remain in read-only image history')
                check(updated['images'][0]['reference']['fileName'] == replacement['spec']['displayName'], 'selected Halo filename is snapshotted without claiming an upload original name')
                await shot('image-history')

                stage = 'editing type requires explicit name clearing'
                await goto_item(other)
                await button('更正实物资料').click()
                await fill('纪念物名称（选填）', 'M503 纪念徽章')
                other_named = await action('PUT', own + '/received-items/' + other['id'], button('保存实物更正').click)
                await expect(button('更正实物资料')).to_be_enabled()
                await button('更正实物资料').click()
                await choose('实物类型 *', '眼球卡')
                await button('保留当前类型').click()
                await expect(select('实物类型 *')).to_contain_text('其他纪念物')
                await expect(page.get_by_label('纪念物名称（选填）', exact=True)).to_have_value('M503 纪念徽章')
                check(True, 'cancelled type change preserves the other-object type and entered name')
                await choose('实物类型 *', '眼球卡')
                await button('清空名称并切换').click()
                await fill('对方完整呼号 *', 'JA1EDIT/P')
                changed = await action('PUT', own + '/received-items/' + other['id'], button('保存实物更正').click)
                fixture['items']['converted'] = changed
                persist()
                check(changed['number'] == other_named['number'] and changed['fields']['kind'] == 'EYEBALL'
                      and changed['fields']['name'] is None, 'confirmed type edit clears the incompatible name while keeping the number')

                stage = 'full exact filters, date bounds and detail round trip'
                await button('返回已收卡片').click()
                await button('查询收到实物').wait_for()
                await choose('实物类型', 'QSL 卡')
                await fill('准确实物编号', qsl['number'])
                await fill('对方完整呼号', 'JA1M503/P')
                await fill('收到日期从（UTC）', '2026-01-01')
                await fill('收到日期至（UTC）', '2026-01-01')
                filtered = await query_list({'kind': 'QSL', 'number': qsl['number'], 'call': 'JA1M503/P', 'from': '2026-01-01', 'to': '2026-01-01'})
                check([item['id'] for item in filtered['items']] == [qsl['id']], 'kind/accurate number/full callsign/inclusive received-date filters select the expected physical receipt')
                await page.get_by_role('link', name='查看', exact=True).click()
                await expect(button('更正实物资料')).to_be_enabled()
                await button('返回已收卡片').click()
                await button('查询收到实物').wait_for()
                route_query = parse_qs(urlsplit(page.url).query)
                check(all(route_query.get(key) == [value] for key, value in {'kind': 'QSL', 'number': qsl['number'], 'call': 'JA1M503/P', 'from': '2026-01-01', 'to': '2026-01-01'}.items()), 'detail return preserves all applied received-item filters')
                await shot('filtered-list')
                await fill('收到日期从（UTC）', '1900-01-01')
                await fill('收到日期至（UTC）', '')
                check((await query_list({'from': '1900-01-01'}))['total'] == 1, 'one-sided lower received-date bound accepts a long legal span')
                await fill('收到日期从（UTC）', '')
                await fill('收到日期至（UTC）', '2099-12-31')
                check((await query_list({'to': '2099-12-31'}))['total'] == 1, 'one-sided upper received-date bound remains inclusive without inventing another bound')
                await fill('收到日期从（UTC）', '2026-02-01')
                await fill('收到日期至（UTC）', '2026-01-01')
                await button('查询收到实物').click()
                await expect(page.get_by_text('收到日期范围的开始日期不能晚于结束日期。', exact=True)).to_be_visible()
                check(True, 'inverted received-date range is clearly rejected before querying')
                await button('清空筛选').click()
                await expect(page.get_by_text('R-000003', exact=True)).to_be_visible()
                check(not set(parse_qs(urlsplit(page.url).query)).intersection({'kind', 'number', 'call', 'from', 'to', 'page'}), 'clear filters removes applied search and resets pagination')

                stage = 'manager soft delete and hidden read-only record'
                await goto_item(changed)
                await button('软删除实物').click()
                await action('POST', own + '/received-items/' + other['id'] + '/soft-delete', button('确认软删除').click)
                await page.get_by_text('此件实物已软删除', exact=True).wait_for()
                check(await button('更正实物资料').count() == 0 and await page.get_by_role('button', name=re.compile('恢复')).count() == 0, 'manager soft-deleted receipt offers neither editing nor restore')
                await button('返回已收卡片').click()
                await button('查询收到实物').wait_for()
                await button('已软删除').click()
                await expect(page.get_by_text(other['number'], exact=True)).to_be_visible()
                check(parse_qs(urlsplit(page.url).query).get('deleted') == ['true'], 'management hidden-list entry shows the retained soft-deleted number')
                await shot('hidden-list')
                await page.get_by_role('link', name='查看', exact=True).click()
                await page.get_by_text('此件实物已软删除', exact=True).wait_for()
                check(call('GET', own + '/received-items/' + other['id'])['softDeleted'], 'hidden physical receipt remains readable through its original identity')

                stage = 'instance switching and inventory independence'
                await page.locator('select').first.select_option(fixture['otherInstance']['callsignId'])
                await button('查询收到实物').wait_for()
                query = parse_qs(urlsplit(page.url).query)
                check(query == {'callsignId': [fixture['otherInstance']['callsignId']]}
                      and '/received?' in page.url and other['id'] not in page.url, 'instance switch leaves received detail and resets hidden/search/page scope')
                await expect(page.get_by_text('此页没有收到实物记录', exact=True)).to_be_visible()
                await shot('switched-instance')
                inventory = call('GET', own + '/cardbatches/' + fixture['batch']['batchId'])
                check(inventory['occupied'] == 0 and inventory['available'] == 5
                      and call('GET', own + '/cards?page=1&size=20')['total'] == 0, 'received creation/edit/images/delete leave physical-card inventory and created Card count untouched')
                check(all('/received-items' in item['path'] for item in mutations), 'every UI business write stays within this fixture received-item capability')
                check(not errors, 'received-item desktop flow has no page exceptions or unintended plugin HTTP errors')
                fixture['finalItems'] = [call('GET', own + '/received-items/' + fixture['items'][name]['id']) for name in ('qsl', 'eyeball', 'other')]
                fixture['finalInventory'] = inventory
                fixture['complete'] = True
                persist()
            except Exception as error:
                fixture['failure'] = {'stage': stage, 'kind': type(error).__name__, 'message': str(error), 'url': page.url}
                persist()
                report['failure'] = {'stage': stage, 'kind': type(error).__name__}
                try:
                    await shot('failure')
                    private.with_suffix('.failure.html').write_text(await page.content(), encoding='utf-8', newline='\n')
                except Exception:
                    report['failureScreenshotUnavailable'] = True
                print('FAIL: ' + stage + ' (' + type(error).__name__ + ')', flush=True)
            finally:
                if response_tasks:
                    await asyncio.gather(*list(response_tasks), return_exceptions=True)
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
    parser.add_argument('--expected-version', default='3.0.0-m5.3.0')
    args = parser.parse_args()
    raise SystemExit(asyncio.run(main(args.run, args.expected_version)))
