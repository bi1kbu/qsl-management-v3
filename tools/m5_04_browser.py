"""M5-04 real desktop UI checks in an independent headless Edge process.

Prepare only until the root agent confirms the expected package is ready.
Every run owns fresh M504 instances; HTTP prepares synthetic facts/stock only.
Link, explicit management unlink/relink and replies are driven through actual UI.
No user tabs, existing fixtures, deployment or process restart are touched.
"""

import argparse
import asyncio
from datetime import datetime, timezone
import http.cookiejar
import json
import re
import sys
from urllib.parse import parse_qs, urlsplit

from playwright.async_api import async_playwright, expect
from m0_smoke import API, BASE, ROOT
from m5_03_smoke import write_json
from m5_04_support import Fixture
from m5_04_smoke import card, get, grant, qso, receipt, setup


async def main(run, expected_version):
    f = Fixture('smoke', 'browser-' + run)
    output = ROOT / 'docs/delivery/evidence' / f'm5-04-browser-{run}.json'
    private = ROOT / '.dev' / f'm5-04-browser-{run}.json'
    assert not output.exists() and not private.exists(), 'Use a new run tag; earlier evidence stays immutable'
    errors, checks, screenshots, writes = [], [], [], []
    report = {'run': run, 'at': datetime.now(timezone.utc).isoformat(),
              'browser': 'independent headless Edge', 'viewport': '1440x1100',
              'scope': 'desktop owner/manager and restricted operator source visibility; no release/relink permission case',
              'checks': checks, 'errors': errors, 'screenshots': screenshots}
    stage = 'verify target ordinary package'
    browser, page, playwright = None, None, None

    def persist():
        f.save()
        write_json(private, {'fixture': str(f.file.relative_to(ROOT)), 'stage': stage,
                             'uiWrites': writes, 'httpTrace': f.trace})

    def check(condition, label):
        checks.append({'check': label, 'passed': bool(condition)})
        if not condition:
            raise AssertionError(label)
        print('PASS: ' + label, flush=True)

    def detail_url(resource, object_id, scope=0):
        segment = 'received' if resource == 'received-items' else 'records'
        return f'{BASE}/console/qsl-cards/{segment}/{object_id}?callsignId={f.saved["scopes"][scope]}'

    async def observe(context, label):
        target = await context.new_page()
        target.set_default_timeout(20000)
        target.on('pageerror', lambda error: errors.append({'kind': 'pageerror', 'context': label,
                                                          'message': str(error)}))
        target.on('console', lambda message: errors.append({'kind': 'consoleerror', 'context': label,
                                                           'message': message.text})
                  if message.type == 'error' else None)
        target.on('response', lambda response: errors.append({'kind': 'http', 'context': label,
                                                              'status': response.status,
                                                              'path': urlsplit(response.url).path})
                  if API in response.url and response.status >= 400 else None)
        return target

    async def context_for(user, label):
        jar = http.cookiejar.LWPCookieJar(str(ROOT / '.dev' / (user['name'] + '.cookies')))
        jar.load(ignore_discard=True)
        context = await browser.new_context(viewport={'width': 1440, 'height': 1100},
                                            locale='zh-CN', timezone_id='Asia/Shanghai')
        await context.add_cookies([{'name': c.name, 'value': c.value, 'domain': c.domain,
                                   'path': c.path, 'secure': c.secure} for c in jar])

        async def guard(route):
            req = route.request
            path = urlsplit(req.url).path
            if req.method not in ('GET', 'HEAD'):
                allowed = path.startswith(f.path('received-items') + '/')
                writes.append({'context': label, 'method': req.method, 'path': path,
                               'body': req.post_data_json})
                persist()
                if not allowed:
                    errors.append({'kind': 'foreign-ui-write-refused', 'context': label})
                    await route.abort()
                    return
            await route.continue_()

        await context.route('**/apis/console.api.qsl.halo.run/v1alpha1/**', guard)
        return context

    def button(label):
        return page.get_by_role('button', name=label, exact=True)

    async def choose(label, option):
        field = page.locator('label').filter(has_text=re.compile('^' + re.escape(label) + '$')).locator('..')
        await field.locator('input').click()
        popup = page.locator('.v-popper__popper--shown').last
        await expect(popup).to_be_visible()
        await popup.get_by_text(option, exact=True).click()

    async def fill(label, value):
        await page.get_by_label(label, exact=True).fill(value)

    async def action(method, path, click):
        async with page.expect_response(lambda response: response.request.method == method
                                        and urlsplit(response.url).path == path) as pending:
            await click()
        response = await pending.value
        if response.status not in (200, 201):
            raise AssertionError('actual UI business action returned HTTP ' + str(response.status))
        return await response.json()

    async def shot(label, target=None):
        target = target or page
        image = output.with_name(output.stem + '-' + label + '.png')
        await target.screenshot(path=str(image), full_page=True)
        screenshots.append(str(image.relative_to(ROOT)).replace('\\', '/'))

    async def goto_item(value):
        target = f.path('received-items', value['id']) + '/card-links'
        async with page.expect_response(lambda response: response.request.method == 'GET'
                                        and urlsplit(response.url).path == target) as pending:
            await page.goto(detail_url('received-items', value['id']))
        response = await pending.value
        if response.status != 200:
            raise AssertionError('actual received association history returned HTTP ' + str(response.status))
        await page.get_by_text('我方卡片关联与历史', exact=True).wait_for()
        await expect(button('更正实物资料')).to_be_enabled()

    async def search_card(value):
        await fill('准确卡片ID', value['cardId'])
        async with page.expect_response(lambda response: response.request.method == 'GET'
                                        and urlsplit(response.url).path.endswith('/card-candidates')) as pending:
            await button('查找我方卡').click()
        candidates = await (await pending.value).json()
        check(len(candidates['items']) == 1 and candidates['items'][0]['cardId'] == value['cardId'],
              'exact Card lookup returns only the selected same-instance candidate')
        await button('核对关联').click()
        return candidates['items'][0]

    async def select_inventory(eye=False):
        design_name = 'reply-design' if eye else 'qsl-card-design'
        batch_name = 'reply-batch' if eye else 'qsl-card-batch'
        design = page.locator('label').filter(has_text=f.saved['design']['name']).filter(
            has=page.locator(f'input[name="{design_name}"]'))
        await design.locator('input').check()
        batch = page.locator('label').filter(has_text=f.saved['batch']['name']).filter(
            has=page.locator(f'input[name="{batch_name}"]'))
        await batch.locator('input').check()

    try:
        plugin = f.call('GET', '/apis/plugin.halo.run/v1alpha1/plugins/qsl-management', user=f.admin,
                        label='read actual installed browser target package')
        report['pluginVersion'] = plugin['spec']['version']
        check(report['pluginVersion'] == expected_version, 'actual installed ordinary package matches requested browser target')
        stage = 'create independent owner fixture and real source facts'
        setup(f)
        first, second = card(f, qso(f, '01')), card(f, qso(f, '02'))
        mismatch = receipt(f, 'EYEBALL', 'BG4M504/9')
        qsl_source = receipt(f)
        real_qso = qso(f, '07')
        eye_sources = [receipt(f, 'EYEBALL'), receipt(f, 'EYEBALL')]
        f.saved['browserInputs'] = {'firstCard': first, 'secondCard': second,
                                    'mismatch': mismatch, 'qslSource': qsl_source,
                                    'realQso': real_qso, 'eyeSources': eye_sources}
        before_qsos = f.call('GET', f.path('qsos') + '?size=100', label='freeze real QSO before actual UI replies')
        before_exchanges = f.call('GET', f.path('eyeball-exchanges') + '?size=100', label='freeze exchange registrations before UI replies')
        persist()
        playwright = await async_playwright().start()
        browser = await playwright.chromium.launch(channel='msedge', headless=True)
        expect.set_options(timeout=20000)
        owner_context = await context_for(f.owner, 'owner-manager')
        page = await observe(owner_context, 'owner-manager')

        stage = 'manual candidate comparison and required difference reason'
        await goto_item(mismatch)
        candidate = await search_card(first)
        await page.get_by_text('来物与我方卡片存在差异或缺项', exact=True).wait_for()
        check(candidate['reasonRequired'] and len(candidate['differences']) == 2,
              'server candidate comparison exposes independent type and full-call differences')
        await expect(button('确认关联此卡')).to_be_disabled()
        check(not writes, 'missing difference reason disables association before any UI business write')
        await fill('差异关联原因 *', 'M504桌面：按实物人工核对类型及后缀差异')
        await shot('candidate-differences')
        linked = await action('POST', f.path('received-items', mismatch['id']) + '/card-links', button('确认关联此卡').click)
        check(linked['current'] and linked['cardId'] == first['cardId'], 'actual UI explicitly creates the selected current association')
        await page.get_by_text('当前关联', exact=False).first.wait_for()
        await page.reload()
        await expect(button('确认解除当前关联')).to_be_visible()
        await expect(button('确认解除当前关联')).to_be_disabled()
        await shot('current-link-after-refresh')

        stage = 'manager two-step unlink and separately confirmed replacement'
        await fill('解除关联原因 *', 'M504桌面：解除错误关联后重新核对')
        await action('POST', f.path('received-items', mismatch['id']) + '/card-links/' + first['cardId'] + '/unlink', button('确认解除当前关联').click)
        await page.get_by_text('当前未关联我方卡片。', exact=True).wait_for()
        await page.get_by_text('历史关联', exact=False).first.wait_for()
        check(not f.call('GET', f.path('received-items', mismatch['id']) + '/card-links',
                         label='read result between explicit unlink and later link')['items'][0]['current'],
              'two-step correction has an observable unassociated state before replacement')
        replacement = await search_card(second)
        check(replacement['managementRequired'], 'server marks corrected replacement as a management action')
        await fill('差异关联原因 *', 'M504桌面：第二步单独确认替代卡')
        await action('POST', f.path('received-items', mismatch['id']) + '/card-links', button('确认关联此卡').click)
        await expect(button('确认解除当前关联')).to_be_visible()
        history = f.call('GET', f.path('received-items', mismatch['id']) + '/card-links', label='read current and historical UI relationships')
        check(len(history['items']) == 2 and sum(row['current'] for row in history['items']) == 1
              and any(row['unlink'] and not row['current'] for row in history['items']),
              'current and ended relationships coexist with original unlink reason and identity')
        await shot('two-step-history')
        await page.goto(detail_url('cards', second['cardId']))
        await page.get_by_text('回卡来源与收到实物关联', exact=True).wait_for()
        await page.get_by_text('M504桌面：第二步单独确认替代卡', exact=False).wait_for()
        check(await page.get_by_text('查看收到实物', exact=True).count() == 1,
              'Card detail shows the reverse current physical receipt and a permitted navigation')
        await shot('card-reverse-link')

        stage = 'QSL reply chooses a real QSO and explicitly creates plus associates'
        await goto_item(qsl_source)
        await page.get_by_text('选择真实QSO创建QSL回卡', exact=True).click()
        await page.get_by_role('checkbox', name=f'选择 {real_qso["call"]} {real_qso["qsoDate"]} {real_qso["timeOn"]}', exact=True).check()
        await button('下一步：卡款与批次').click()
        await select_inventory()
        await button('下一步：核对内容').click()
        await expect(button('确认创建一张QSL回卡并关联实物')).to_be_enabled()
        await shot('qsl-reply-review')
        qsl_reply = await action('POST', f.path('received-items', qsl_source['id']) + '/reply-qsl', button('确认创建一张QSL回卡并关联实物').click)
        await page.wait_for_url('**/records/' + qsl_reply['cardId'] + '?**')
        await page.get_by_text('创建来源：', exact=False).wait_for()
        check(qsl_reply['currentQsoIds'] == [real_qso['qsoId']]
              and qsl_reply['qsoSnapshots'][0]['qsoId'] == real_qso['qsoId'],
              'actual QSL reply contains the explicitly chosen real QSO snapshot')
        check(f.call('GET', f.path('qsos') + '?size=100', label='reread real QSO after QSL UI reply') == before_qsos,
              'actual QSL UI reply adds no fake QSO and preserves source facts')
        await shot('qsl-reply-source')
        f.saved['browserQslReply'] = qsl_reply
        persist()

        stage = 'direct online and offline eye replies require actual UTC facts'
        eye_replies = []
        for kind, source in zip(('ONLINE', 'OFFLINE'), eye_sources):
            await goto_item(source)
            await button('直接创建眼球回卡').click()
            await page.get_by_text('从此实物直接创建眼球回卡', exact=True).wait_for()
            await expect(page.get_by_label('交换日期（UTC）*', exact=True)).to_have_value('')
            await expect(page.get_by_label('交换时间（UTC）*', exact=True)).to_have_value('')
            await expect(page.get_by_label('我方完整呼号 *', exact=True)).to_have_value('')
            await expect(page.get_by_label('对方完整呼号 *', exact=True)).to_have_value('')
            check(True, kind + ' direct reply does not substitute received date, midnight or default calls')
            if kind == 'OFFLINE':
                await choose('办理类型 *', '线下眼球')
                await fill('实际交换场合名称 *', 'M504桌面实际线下交流')
            for label, value in [('我方完整呼号 *', 'BI1M504/P'), ('对方完整呼号 *', 'BG4M504/P'),
                                 ('交换日期（UTC）*', '2026-10-27'), ('交换时间（UTC）*', '13:14:15'),
                                 ('地点（选填）', 'M504实际交换地点'), ('留言（选填）', 'M504回卡独立快照留言')]:
                await fill(label, value)
            await select_inventory(eye=True)
            await shot(kind.lower() + '-reply-form')
            reply = await action('POST', f.path('received-items', source['id']) + '/reply-eyeball', button('确认创建一张眼球回卡并关联实物').click)
            await page.wait_for_url('**/records/' + reply['cardId'] + '?**')
            await page.get_by_text('创建来源：', exact=False).wait_for()
            check(reply['type'] == 'EYEBALL_' + kind and reply['eyeball']['exchangeId'] is None
                  and reply['currentExchangeId'] is None and reply['currentQsoIds'] == reply['qsoSnapshots'] == [],
                  kind + ' UI reply creates one received-source Card without exchange or QSO identity')
            check(reply['eyeball']['fields']['exchangeDate'] == '2026-10-27'
                  and reply['eyeball']['fields']['exchangeTime'] == '13:14:15',
                  kind + ' UI reply preserves the actually entered UTC date and second precision')
            await page.reload()
            await page.get_by_text('创建来源：', exact=False).wait_for()
            check(await page.get_by_text('当前关联已释放；以上保留历史快照。', exact=True).count() == 0,
                  kind + ' direct reply refresh does not mistake absent exchange registration for release')
            await shot(kind.lower() + '-reply-source')
            eye_replies.append(reply)
        f.saved['browserEyeReplies'] = eye_replies
        persist()
        check(f.call('GET', f.path('eyeball-exchanges') + '?size=100', label='read exchanges after direct UI eye replies') == before_exchanges
              and f.call('GET', f.path('qsos') + '?size=100', label='read QSO after direct UI eye replies') == before_qsos,
              'direct UI eye replies create neither exchange registrations nor synthetic QSO')

        stage = 'instance switch discards old detail scope'
        await goto_item(mismatch)
        await page.locator('select').first.select_option(f.saved['scopes'][1])
        await button('查询收到实物').wait_for()
        check(parse_qs(urlsplit(page.url).query) == {'callsignId': [f.saved['scopes'][1]]}
              and mismatch['id'] not in page.url,
              'instance switch leaves the original detail and removes its object and filter scope')
        await page.get_by_text('此页没有收到实物记录', exact=True).wait_for()
        await shot('switched-instance')

        stage = 'restricted source opacity and site read-only provenance'
        current_source = get(f, 'received-items', eye_sources[0]['id'])
        f.call('POST', f.path('received-items', current_source['id']) + '/soft-delete',
               {'version': current_source['version']}, label='prepare hidden source only inside browser fixture')
        f.saved['browserOperatorGrant'] = grant(f, 'OPERATE')
        operator_context = await context_for(f.operator, 'restricted-operator')
        operator_page = await observe(operator_context, 'restricted-operator')
        await operator_page.goto(detail_url('cards', eye_replies[0]['cardId']))
        await operator_page.get_by_text('此卡从收到实物直接创建；来源实物无查看权限。', exact=True).wait_for()
        await operator_page.get_by_text('关联实物无查看权限。', exact=True).wait_for()
        body = await operator_page.locator('body').inner_text()
        check(current_source['id'] not in body and current_source['number'] not in body
              and await operator_page.get_by_text('查看来源实物', exact=True).count() == 0
              and await operator_page.get_by_text('查看收到实物', exact=True).count() == 0,
              'restricted Card detail renders opaque source/history without physical receipt number, ID or navigation')
        await shot('restricted-source', operator_page)
        admin_context = await context_for(f.admin, 'site-superuser')
        admin_page = await observe(admin_context, 'site-superuser')
        await admin_page.goto(f'{BASE}/console/qsl-audit/cards/{eye_replies[0]["cardId"]}?callsignId={f.saved["scopes"][0]}')
        await admin_page.get_by_text('创建来源：', exact=False).wait_for()
        await admin_page.get_by_text('实物已软删除', exact=False).first.wait_for()
        check(await admin_page.get_by_text('查看来源实物', exact=True).count() == 1,
              'site read-only Card inspection reuses the authorized source and relation display')
        await shot('site-source-readonly', admin_page)

        stage = 'final UI writes, inventory and runtime diagnostics'
        stock = get(f, 'cardbatches', f.saved['batch']['batchId'])
        check(stock['occupied'] == 5 and stock['available'] == 35
              and stock['qslOccupied'] == 3 and stock['onlineEyeballOccupied'] == 1
              and stock['offlineEyeballOccupied'] == 1,
              'manual links consume no inventory; each actual UI reply contributes exactly one physical Card')
        check(len(writes) == 6 and all(row['path'].startswith(f.path('received-items') + '/') for row in writes),
              'all six UI writes are the intended isolated link/unlink/relink and three explicit replies')
        check(not errors, 'desktop flows report zero console errors, page exceptions or unintended business HTTP errors')
        f.saved['complete'] = True
        f.saved['browserFinalStock'] = stock
        persist()
    except Exception as error:
        f.saved['browserFailure'] = {'stage': stage, 'type': type(error).__name__, 'message': str(error),
                                     'url': page.url if page else None}
        report['failure'] = {'stage': stage, 'type': type(error).__name__}
        persist()
        if page:
            try:
                await shot('failure')
                private.with_suffix('.failure.html').write_text(await page.content(), encoding='utf-8', newline='\n')
            except Exception:
                report['failureScreenshotUnavailable'] = True
        print('FAIL: ' + stage + ' (' + type(error).__name__ + ')', flush=True)
    finally:
        if browser:
            await browser.close()
        if playwright:
            await playwright.stop()
    report['passed'] = f.saved['complete'] and not errors and all(row['passed'] for row in checks)
    report['testCount'] = len(checks)
    report['finishedAt'] = datetime.now(timezone.utc).isoformat()
    write_json(output, report)
    print('REPORT: ' + str(output.relative_to(ROOT)), flush=True)
    return 0 if report['passed'] else 1


async def readback(run, source_run, candidate_run, expected_version, difference_only=False):
    """Reopen completed own fixture after the final ordinary-package restart.

    All browser business writes are refused. Existing fixture/evidence files
    are read only, including the first incomplete run used for label checking.
    """
    f = Fixture('readback', 'browser-' + source_run)
    output = ROOT / 'docs/delivery/evidence' / f'm5-04-browser-readback-{run}.json'
    private = ROOT / '.dev' / f'm5-04-browser-readback-{run}.json'
    assert not output.exists() and not private.exists(), 'Readback evidence requires a fresh tag'
    errors, checks, screenshots, refused_writes = [], [], [], []
    report = {'run': run, 'sourceRun': source_run, 'at': datetime.now(timezone.utc).isoformat(),
              'browser': 'independent headless Edge', 'viewport': '1440x1100', 'readOnly': True,
              'differenceTextOnly': difference_only,
              'checks': checks, 'errors': errors, 'screenshots': screenshots}
    browser, playwright, page = None, None, None
    stage = 'final ordinary package identity'

    def check(condition, label):
        checks.append({'check': label, 'passed': bool(condition)})
        assert condition, label
        print('PASS: ' + label, flush=True)

    async def create_page(user, label):
        jar = http.cookiejar.LWPCookieJar(str(ROOT / '.dev' / (user['name'] + '.cookies')))
        jar.load(ignore_discard=True)
        context = await browser.new_context(viewport={'width': 1440, 'height': 1100}, locale='zh-CN')
        await context.add_cookies([{'name': c.name, 'value': c.value, 'domain': c.domain,
                                   'path': c.path, 'secure': c.secure} for c in jar])

        async def readonly(route):
            if route.request.method not in ('GET', 'HEAD'):
                refused_writes.append({'context': label, 'method': route.request.method,
                                       'path': urlsplit(route.request.url).path})
                await route.abort()
            else:
                await route.continue_()

        await context.route('**/apis/console.api.qsl.halo.run/v1alpha1/**', readonly)
        target = await context.new_page()
        target.set_default_timeout(20000)
        target.on('pageerror', lambda error: errors.append({'kind': 'pageerror', 'context': label,
                                                          'message': str(error)}))
        target.on('console', lambda message: errors.append({'kind': 'consoleerror', 'context': label,
                                                           'message': message.text}) if message.type == 'error' else None)
        target.on('response', lambda response: errors.append({'kind': 'http', 'context': label,
                                                              'status': response.status,
                                                              'path': urlsplit(response.url).path})
                  if API in response.url and response.status >= 400 else None)
        return target

    def url(resource, value, scope=None):
        segment = 'received' if resource == 'received-items' else 'records'
        object_id = value['id'] if resource == 'received-items' else value['cardId']
        return f'{BASE}/console/qsl-cards/{segment}/{object_id}?callsignId={scope or f.saved["scopes"][0]}'

    async def shot(label):
        target = output.with_name(output.stem + '-' + label + '.png')
        await page.screenshot(path=str(target), full_page=True)
        screenshots.append(str(target.relative_to(ROOT)).replace('\\', '/'))

    try:
        plugin = f.call('GET', '/apis/plugin.halo.run/v1alpha1/plugins/qsl-management', user=f.admin,
                        label='read final ordinary package identity')
        report['pluginVersion'] = plugin['spec']['version']
        check(report['pluginVersion'] == expected_version, 'final ordinary package identity matches readback target')
        playwright = await async_playwright().start()
        browser = await playwright.chromium.launch(channel='msedge', headless=True)
        expect.set_options(timeout=20000)
        page = await create_page(f.owner, 'owner-manager')
        if not difference_only:
            stage = 'retained current and historical relationships'
            mismatch = f.saved['browserInputs']['mismatch']
            await page.goto(url('received-items', mismatch))
            await expect(page.get_by_role('button', name='确认解除当前关联', exact=True)).to_be_visible()
            await page.get_by_text('历史关联', exact=False).first.wait_for()
            await page.get_by_text('M504桌面：第二步单独确认替代卡', exact=False).wait_for()
            await page.get_by_text('M504桌面：解除错误关联后重新核对', exact=False).wait_for()
            check(True, 'final ordinary UI reads the same current link, old link and explicit management unlink history')
            await shot('retained-current-history')

            stage = 'retained QSL and direct eye sources'
            for label, value in [('qsl', f.saved['browserQslReply']),
                                 ('online', f.saved['browserEyeReplies'][0]),
                                 ('offline', f.saved['browserEyeReplies'][1])]:
                await page.goto(url('cards', value))
                await page.get_by_text('创建来源：', exact=False).wait_for()
                current = f.call('GET', f.path('cards', value['cardId']), label='read retained ' + label + ' Card facts')
                check(current == value, label + ' Card identity, version and independent snapshot survive ordinary-package restart')
                check(await page.get_by_text('当前关联已释放；以上保留历史快照。', exact=True).count() == 0,
                      label + ' final detail keeps received-source provenance separate from absent exchange registration')
                await shot(label + '-retained-source')

            stage = 'restricted source and site authorized inspection'
            page = await create_page(f.operator, 'restricted-operator')
            online = f.saved['browserEyeReplies'][0]
            hidden = f.saved['browserInputs']['eyeSources'][0]
            await page.goto(url('cards', online))
            await page.get_by_text('此卡从收到实物直接创建；来源实物无查看权限。', exact=True).wait_for()
            await page.get_by_text('关联实物无查看权限。', exact=True).wait_for()
            body = await page.locator('body').inner_text()
            check(hidden['id'] not in body and hidden['number'] not in body
                  and await page.get_by_text('查看来源实物', exact=True).count() == 0,
                  'final operator UI keeps hidden receipt identity and source navigation opaque')
            await shot('restricted-retained-source')
            page = await create_page(f.admin, 'site-superuser')
            await page.goto(f'{BASE}/console/qsl-audit/cards/{online["cardId"]}?callsignId={f.saved["scopes"][0]}')
            await page.get_by_text('创建来源：', exact=False).wait_for()
            await page.get_by_text('实物已软删除', exact=False).first.wait_for()
            check(await page.get_by_text('查看来源实物', exact=True).count() == 1,
                  'final site read-only inspection retains the authorized source and hidden-state label')
            await shot('site-retained-source')

        stage = 'final Chinese difference label using earlier untouched own fixture'
        candidate_fixture = json.loads((ROOT / '.dev' / f'm5-04-browser-{candidate_run}-fixture.json').read_text(encoding='utf-8'))
        assert candidate_fixture['base'] == BASE and candidate_fixture['browserFailure'], 'candidate proof must use the recorded incomplete own run'
        page = await create_page(f.owner, 'candidate-label-owner')
        source = candidate_fixture['browserInputs']['mismatch']
        await page.goto(url('received-items', source, candidate_fixture['scopes'][0]))
        await page.get_by_label('准确卡片ID', exact=True).fill(candidate_fixture['browserInputs']['firstCard']['cardId'])
        await page.get_by_role('button', name='查找我方卡', exact=True).click()
        await page.get_by_role('button', name='核对关联', exact=True).click()
        await page.get_by_text('类型：来物 眼球卡；我方卡 QSL 卡', exact=True).wait_for()
        check(await page.get_by_text(re.compile(r'^type[：:]')).count() == 0,
              'final candidate comparison uses Chinese business type labels and values without internal enums')
        original_call = source['fields']['call']
        card_call = candidate_fixture['browserInputs']['firstCard']['qsoSnapshots'][0]['call']
        await page.get_by_text(f'对方完整呼号：来物 {original_call}；我方卡 {card_call}', exact=True).wait_for()
        check(True, 'type presentation keeps both complete counterpart calls and their original suffixes unchanged')
        await expect(page.get_by_role('button', name='确认关联此卡', exact=True)).to_be_disabled()
        await shot('chinese-difference-label')
        check(not refused_writes, 'final UI readback makes zero business write requests')
        check(not errors, 'final UI readback has zero console errors, page exceptions and unintended HTTP errors')
    except Exception as error:
        report['failure'] = {'stage': stage, 'type': type(error).__name__}
        write_json(private, {'stage': stage, 'error': str(error), 'trace': f.trace, 'refusedWrites': refused_writes})
        if page:
            try:
                await shot('failure')
            except Exception:
                report['failureScreenshotUnavailable'] = True
        print('FAIL: ' + stage + ' (' + type(error).__name__ + ')', flush=True)
    finally:
        if browser:
            await browser.close()
        if playwright:
            await playwright.stop()
    report['passed'] = 'failure' not in report and not errors and not refused_writes
    report['testCount'] = len(checks)
    report['finishedAt'] = datetime.now(timezone.utc).isoformat()
    write_json(output, report)
    if not private.exists():
        write_json(private, {'trace': f.trace, 'refusedWrites': refused_writes})
    print('REPORT: ' + str(output.relative_to(ROOT)), flush=True)
    return 0 if report['passed'] else 1


if __name__ == '__main__':
    sys.stdout.reconfigure(encoding='utf-8')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--run', required=True, help='new lowercase tag; earlier fixtures are never reused')
    parser.add_argument('--expected-version', default='3.0.0-m5.4.0')
    parser.add_argument('--readback-from', help='completed browser run to reopen with GET-only browser guard')
    parser.add_argument('--candidate-from', default='verified', help='earlier incomplete own run with unlinked comparison input')
    parser.add_argument('--difference-only', action='store_true', help='read only the final candidate business-type wording and original calls')
    args = parser.parse_args()
    raise SystemExit(asyncio.run(readback(args.run, args.readback_from, args.candidate_from, args.expected_version, args.difference_only)
                                if args.readback_from else main(args.run, args.expected_version)))
