"""M6-01 desktop checks in a separate headless Edge, using fresh private fixtures.

Run only after the root confirms deployment READY. Reuses the HTTP tool's safe
source pool, then drives parcel writes through the real UI. Existing fixtures,
old user roles, deployment, containers and user browser tabs are never changed.
"""

import argparse
import asyncio
from copy import deepcopy
from datetime import datetime, timezone
import http.cookiejar
import json
import re
import sys
from urllib.parse import parse_qs, urlsplit

from playwright.async_api import async_playwright, expect
from m0_smoke import API, BASE, ROOT
from m5_03_smoke import write_json
from m5_05_smoke import PUBLIC
from m6_01_smoke import Fixture, X, action as card_action, bureau_fields, grant, pool, token


async def main(run, version, pool_from=None, continue_from=None, finish_from=None):
    assert re.fullmatch('[a-z0-9-]+', run)
    evidence = ROOT / 'docs/delivery/evidence' / f'm6-01-browser-{run}.json'
    private = ROOT / '.dev' / f'm6-01-browser-{run}.json'
    assert not evidence.exists() and not private.exists(), 'use a fresh immutable run tag'
    f = Fixture('smoke', 'browser-' + run)
    checks, errors, network, screenshots, writes = [], [], [], [], []
    host_console, host_requests = [], []
    injected_aborts = []
    inject_return_abort = False
    report = {'run': run, 'at': datetime.now(timezone.utc).isoformat(),
              'browser': 'independent headless Edge', 'viewport': '1440x1100',
              'checks': checks, 'errors': errors, 'screenshots': screenshots}
    assert sum(bool(value) for value in (pool_from, continue_from, finish_from)) <= 1
    known_parcels = set()
    contexts = []
    traced_contexts = []
    browser = playwright = page = None
    stage = 'expected ordinary package identity'

    def save_private():
        f.save()
        write_json(private, {'fixture': str(f.file.relative_to(ROOT)), 'stage': stage,
                             'writes': writes, 'httpTrace': f.trace, 'network': network,
                             'injectedAborts': injected_aborts})

    def check(value, label):
        checks.append({'check': label, 'passed': bool(value)})
        assert value, label
        print('PASS:', label, flush=True)

    def classify_host_errors():
        failed_contexts = {row['context'] for row in host_requests}
        for row in host_console:
            if row['context'] not in failed_contexts and row not in errors:
                errors.append(row)

    def button(text, target=None):
        return (target or page).get_by_role('button', name=text, exact=True)

    def card_url(card, index=0, edit=False):
        return f'{BASE}/console/qsl-cards/records/{card["cardId"]}' + ('/edit' if edit else '') + '?callsignId=' + f.saved['scopes'][index]

    def parcel_url(parcel, site=False, index=0):
        return f'{BASE}/console/' + ('qsl-shipping/' if site else 'qsl-cards/parcels/') + parcel['parcelId'] + ('' if site else '?callsignId=' + f.saved['scopes'][index])

    async def observe(context, name):
        target = await context.new_page()
        target.set_default_timeout(20000)
        target.on('pageerror', lambda error: errors.append({'kind': 'pageerror', 'context': name, 'stage': stage,
                                                          'path': urlsplit(target.url).path, 'message': str(error)}))
        def console_seen(msg):
            if msg.type != 'error':
                return
            destination = (network if msg.text.startswith('Failed to load resource:') else
                           host_console if msg.text.startswith('检查更新失败:') else errors)
            destination.append({'kind': 'console', 'context': name, 'stage': stage,
                                'path': urlsplit(target.url).path, 'message': msg.text})

        def request_failed(req):
            if req.url.startswith('https://releases.halo.run/api/check?'):
                host_requests.append({'context': name, 'endpoint': req.url, 'failure': req.failure})

        target.on('console', console_seen)
        target.on('requestfailed', request_failed)

        def response_seen(response):
            path = urlsplit(response.url).path
            if (API not in path and PUBLIC not in path) or response.status < 400:
                return
            blocked_prefix = API + '/instances/' + f.saved['scopes'][0]
            expected = (f.saved.get('browserBlocked') and response.status == 403
                        and response.request.method == 'GET' and path.startswith(blocked_prefix)
                        and (path == blocked_prefix + '/carddesigns' or path.endswith('/received-links')))
            (network if expected else errors).append({'kind': 'expected-http' if expected else 'unexpected-http',
                'context': name, 'status': response.status, 'path': path})

        target.on('response', response_seen)
        return target

    async def context_for(user, name):
        f.call('GET', API + '/card-instances', user=user, label='warm dedicated browser session')
        jar = http.cookiejar.LWPCookieJar(str(ROOT / '.dev' / (user['name'] + '.cookies')))
        jar.load(ignore_discard=True)
        context = await browser.new_context(viewport={'width': 1440, 'height': 1100}, locale='zh-CN', timezone_id='Asia/Shanghai')
        contexts.append(context)
        await context.add_cookies([{'name': cookie.name, 'value': cookie.value, 'domain': cookie.domain,
                                   'path': cookie.path, 'secure': cookie.secure} for cookie in jar])

        async def guard(route):
            nonlocal inject_return_abort
            req = route.request
            path = urlsplit(req.url).path
            if req.method not in ('GET', 'HEAD'):
                body = req.post_data_json
                local = any(path.startswith(API + '/instances/' + scope + '/parcels')
                            or path.startswith(API + '/instances/' + scope + '/cards/')
                            for scope in f.saved['scopes'])
                site = path == API + '/parcels' or any(path.startswith(API + '/parcels/' + value + '/') for value in known_parcels)
                allowed = local or site
                if path.endswith('/parcels') or path.endswith('/add-cards'):
                    allowed = allowed and all(row['callsignId'] in f.saved['scopes'] and all(
                        card['cardId'] in f.saved['resources']['cards'] for card in row['cards']) for row in body['groups'])
                writes.append({'method': req.method, 'path': path, 'body': body, 'allowed': allowed})
                save_private()
                if not allowed:
                    errors.append({'kind': 'foreign-write-refused', 'context': name})
                    await route.abort()
                    return
                if inject_return_abort and path.endswith('/return-card'):
                    inject_return_abort = False
                    injected_aborts.append({'context': name, 'path': path, 'request': body,
                                            'effect': 'browser abort before route.continue; no server mutation'})
                    save_private()
                    await route.abort('connectionreset')
                    return
            await route.continue_()

        await context.route('**/apis/console.api.qsl.halo.run/v1alpha1/**', guard)
        return context

    async def choose(label, option):
        field = page.locator('label').filter(has_text=re.compile('^' + re.escape(label) + '$')).locator('..')
        await field.locator('input').click()
        popup = page.locator('.v-popper__popper--shown').last
        await expect(popup).to_be_visible()
        await popup.get_by_text(option, exact=True).click()

    async def select_card(card):
        paragraph = page.get_by_text(card['cardId'], exact=True)
        await paragraph.locator('..').locator('..').get_by_role('button', name='核对并选入', exact=True).click()
        await expect(page.get_by_text(card['cardId'] + ' · 版本 ' + str(card['version']), exact=True)).to_be_visible()

    async def action(method, path, click, statuses=(200, 201)):
        async with page.expect_response(lambda response: response.request.method == method and urlsplit(response.url).path == path) as pending:
            await click()
        response = await pending.value
        check(response.status in statuses, 'actual UI mutation returns the expected business result')
        return await response.json()

    async def shot(name, target=None):
        target = target or page
        file = evidence.with_name(evidence.stem + '-' + name + '.png')
        await target.screenshot(path=str(file), full_page=True,
                                mask=[target.get_by_label('本组专属确认链接', exact=True)])
        screenshots.append(str(file.relative_to(ROOT)).replace('\\', '/'))

    async def finish_create(site=False):
        await button('核对完整包裹内容').click()
        await page.get_by_text('本次物理寄送快照', exact=True).wait_for()
        result = await action('POST', API + ('/parcels' if site else '/instances/' + f.saved['scopes'][0] + '/parcels'),
                              button('确认创建物理包裹').click, (201,))
        known_parcels.add(result['parcelId'])
        f.remember('parcels', result, site=site)
        await page.get_by_text('包裹状态', exact=True).wait_for()
        return result

    try:
        plugin = f.call('GET', '/apis/plugin.halo.run/v1alpha1/plugins/qsl-management', admin=True,
                        label='read ordinary browser target identity')
        check(plugin['spec']['version'] == version and plugin['status']['phase'] == 'STARTED', 'expected ordinary package is actually started')
        report['pluginVersion'] = version
        stage = 'fresh source pool in two distinct dedicated instances'
        if pool_from or continue_from or finish_from:
            source_run = pool_from or continue_from or finish_from
            assert re.fullmatch('[a-z0-9-]+', source_run) and source_run != run
            earlier = json.loads((ROOT / '.dev' / f'm6-01-browser-{source_run}.json').read_text(encoding='utf-8'))
            saved = json.loads((ROOT / '.dev' / f'm6-01-browser-{source_run}-fixture.json').read_text(encoding='utf-8'))
            assert not saved.get('browserComplete')
            if not (continue_from or finish_from): assert not earlier['writes'] and not saved['resources'].get('parcels')
            else: assert len(saved['resources']['parcels']) == 2 and len(saved['siteParcels']) == 1
            assert saved['base'] == BASE and len(saved['scopes']) == 2 and all(row['callsign'] == 'BI1M601' for row in saved['instances'])
            f.saved = deepcopy(saved)
            f.saved['browserPoolFrom'] = source_run
            if continue_from or finish_from: f.saved['browserContinueFrom'] = continue_from or finish_from
            f.operator = json.loads((ROOT / '.dev' / f'm6-01-browser-{source_run}-credentials.json').read_text(encoding='utf-8'))['operator']
            write_json(f.credentials_file, {'base': BASE, 'operator': f.operator})
            inputs = f.saved['browserInputs']
            a, b, ea, eb, direct_eye, complex_card, bureau = (inputs[key] for key in ('a', 'b', 'ea', 'eb', 'directEye', 'complex', 'bureau'))
            if continue_from or finish_from:
                known_parcels.update(saved['resources']['parcels'])
                report['continuedFrom'] = continue_from or finish_from
                check(True, 'continue only the two recorded dedicated parcels, preserving all prior evidence and avoiding duplicate mutations')
            else:
                check(True, 'reuse only the earlier dedicated source pool with zero UI writes and no parcels; original failed evidence remains immutable')
        else:
            a, b, ea, eb, direct_eye = pool(f)
            complex_qso = f.create('qsos', activityId=f.saved['instances'][0]['defaultActivity']['activityId'],
                qsoDate='2026-10-28', timeOn='14:17', stationCallsign='BI1M601/P', call='JA1/BA1M601/P', callSubject='BA1M601',
                mode='SSB', band='20m', myCity='M601桌面测试', qth='M601桌面复杂呼号')
            complex_card = card_action(f, f.create('cards', batchId=f.saved['batches'][0]['batchId'], qsoIds=[complex_qso['qsoId']]), 'complete')
            f.saved['grant'] = grant(f, 'OPERATE')
            bureau = f.call('POST', API + '/bureaus', {'requestId': token(), **bureau_fields(name='M601桌面局-' + run)}, (201,),
                            'prepare a new Bureau only for this browser fixture')
            f.saved['bureauIds'].append(bureau['id'])
            f.saved['browserInputs'] = {'a': a, 'b': b, 'ea': ea, 'eb': eb, 'directEye': direct_eye, 'complex': complex_card, 'bureau': bureau}
        save_private()
        playwright = await async_playwright().start()
        browser = await playwright.chromium.launch(channel='msedge', headless=True)
        expect.set_options(timeout=20000)
        owner = await context_for(f.owner, 'owner')
        admin = await context_for(f.admin, 'superuser')
        operator = await context_for(f.operator, 'operator-A-only')

        if not (continue_from or finish_from):
            stage = 'same-instance multi-card direct packing through the real UI'
            page = await observe(owner, 'owner')
            await page.goto(f'{BASE}/console/qsl-cards/packing?callsignId={f.saved["scopes"][0]}&cardId={a[0]["cardId"]}')
            await expect(page.get_by_label('最终接收主呼号 *', exact=True)).to_have_value(X)
            check(await page.get_by_label('最终接收主呼号 *', exact=True).get_attribute('readonly') is not None,
                  'ordinary single-known-suffix Card fixes the initial recipient main call')
            await page.get_by_text(a[2]['cardId'], exact=True).locator('..').locator('..').get_by_role('button', name='核对并选入', exact=True).click()
            await page.get_by_text(re.compile('此卡可确定的主呼号为 .*请换选对应主呼号组')).wait_for()
            check(await page.get_by_text(a[2]['cardId'] + ' · 版本 ' + str(a[2]['version']), exact=True).count() == 0,
                  'choosing a different deterministic recipient reports change-group guidance without changing the selection')
            await select_card(ea)
            await button('新建另一接收人组').click()
            await select_card(complex_card)
            complex_main = page.get_by_label('最终接收主呼号 *', exact=True).nth(1)
            check(await complex_main.get_attribute('readonly') is None, 'complex complete calls retain an explicit manual main-call field')
            await complex_main.fill('BA1M601')
            await button('移除此组本次选择').nth(1).click()
            await page.get_by_label('本组本次邮箱（选填）', exact=True).fill('ui-a@example.invalid')
            await page.get_by_label(re.compile(r'^收件人\s*\*?$')).fill('M601桌面人工收件人')
            await page.get_by_label('地址第一行 · 行政区').fill('北京市海淀区')
            await page.get_by_label('地址第二行 · 街道、门牌号等').fill('M601桌面人工选定共同地址')
            direct = await finish_create()
            check(len(direct['groups']) == 1 and set(direct['groups'][0]['cardIds']) == {a[0]['cardId'], ea['cardId']},
                  'actual UI creates one same-instance group containing QSL and online eye Cards')
            await shot('direct-multi-card')

            stage = 'append to the existing nonempty confirmation group'
            await button('向此包裹追加卡片').click()
            await button('选入现有组 · ' + X).click()
            await select_card(a[1])
            direct = await action('POST', f.path('parcels', direct['parcelId']) + '/add-cards', button('确认追加本次所选卡片').click)
            check(len(direct['groups']) == 1 and len(direct['groups'][0]['cardIds']) == 3, 'UI append reuses the selected active group and preserves its email')
            await page.get_by_text('包裹状态', exact=True).wait_for()
            await button('确认完成投递').click()
            await page.get_by_label('实际投递方式 *', exact=True).fill('M601桌面挂号')
            direct = await action('POST', f.path('parcels', direct['parcelId']) + '/dispatch', button('已实际交寄，确认投递').click)
            await button('获取本组确认链接').click()
            link = await page.get_by_label('本组专属确认链接', exact=True).input_value()
            pieces = urlsplit(link).fragment.split('/')
            check(pieces[:2] == [direct['parcelId'], direct['groups'][0]['groupId']], 'UI obtains the explicitly selected group capability')
            public = await browser.new_context(viewport={'width': 375, 'height': 900}, locale='zh-CN')
            contexts.append(public)
            access = {'parcelId': pieces[0], 'groupId': pieces[1], 'token': pieces[2]}

            async def public_guard(route):
                req = route.request
                path = urlsplit(req.url).path
                body = req.post_data_json
                allowed = req.method == 'POST' and path in (PUBLIC + '/view', PUBLIC + '/confirm') and all(body.get(key) == value for key, value in access.items())
                if path == PUBLIC + '/confirm':
                    writes.append({'method': req.method, 'path': path, 'body': body, 'allowed': allowed})
                    save_private()
                if not allowed:
                    errors.append({'kind': 'foreign-public-request-refused'})
                    await route.abort()
                else:
                    await route.continue_()

            await public.route('**' + PUBLIC + '/**', public_guard)
            public_page = await observe(public, 'public-one-group')
            async with public_page.expect_response(lambda response: urlsplit(response.url).path == PUBLIC + '/view') as public_read:
                await public_page.goto(link)
            public_value = await (await public_read.value).json()
            await public_page.get_by_role('button', name='我已收到以上全部卡片', exact=True).wait_for()
            public_text = await public_page.locator('body').inner_text()
            check(all(card_id in public_text for card_id in direct['groups'][0]['cardIds']) and b[0]['cardId'] not in public_text,
                  'public group page contains exactly its own selected Card identities')
            check(set(public_value) == {'senderCallsign', 'recipientCallsign', 'cards', 'confirmedAt'} and all(
                value not in json.dumps(public_value, ensure_ascii=False) for value in ['M601桌面人工收件人', 'M601桌面人工选定共同地址', 'ui-a@example.invalid', 'M601私有地点', 'M601私有留言']),
                'anonymous multi-card group view omits contact, email, private eye facts and foreign groups')
            check(await public_page.evaluate('document.documentElement.scrollWidth <= window.innerWidth'), '375px public multi-card page has no horizontal overflow')
            await shot('public-375-own-group', public_page)
            await public_page.set_viewport_size({'width': 390, 'height': 900})
            await public_page.get_by_role('button', name='我已收到以上全部卡片', exact=True).click()
            await public_page.get_by_role('button', name='已全部收到，确认', exact=True).wait_for()
            check(await public_page.evaluate('document.documentElement.scrollWidth <= window.innerWidth'), '390px public whole-group confirmation remains inside the viewport')
            await shot('public-390-whole-group-confirmation', public_page)
            async with public_page.expect_response(lambda response: urlsplit(response.url).path == PUBLIC + '/confirm') as public_confirm:
                await public_page.get_by_role('button', name='已全部收到，确认', exact=True).click()
            confirmed_response = await public_confirm.value
            confirmed = await confirmed_response.json()
            check(confirmed_response.status == 200 and confirmed['confirmedAt'] is not None, '390px explicit confirmation records receipt of the complete selected group')
            await public_page.get_by_text(re.compile('已确认收到')).wait_for()
            await shot('public-390-confirmed', public_page)
            f.saved['publicReceipts'].append({'body': access, 'groupScope': f.saved['scopes'][0], 'confirmed': confirmed})
            direct = f.get('parcels', direct['parcelId'])

            stage = 'superuser Bureau packing across distinct same-name instances'
            page = await observe(admin, 'superuser')
            await page.goto(BASE + '/console/qsl-shipping/packing')
            await choose('查找卡片的来源实例', 'BI1M601 · ' + f.saved['scopes'][0])
            await select_card(a[3])
            await select_card(direct_eye)
            await page.get_by_label('本组本次邮箱（选填）', exact=True).fill('ui-a-mixed@example.invalid')
            await choose('查找卡片的来源实例', 'BI1M601 · ' + f.saved['scopes'][1])
            await select_card(b[0])
            await select_card(eb)
            await page.get_by_label('本组本次邮箱（选填）', exact=True).nth(1).fill('ui-b-hidden@example.invalid')
            await choose('本次路线 *', '卡片局中转')
            await page.get_by_label('查找正式卡片局', exact=True).fill(bureau['name'])
            await button('查询可用卡片局').click()
            await button('选用并核对此卡片局').click()
            await button('使用中转快照').click()
            await page.get_by_label('地址第二行 · 街道、门牌号等').fill('M601桌面本次人工修改中转地址')
            mixed = await finish_create(site=True)
            check(len(mixed['groups']) == 2 and len({row['callsignId'] for row in mixed['groups']}) == 2
                  and mixed['route'] == 'BUREAU' and mixed['addressLine1'] == bureau['addressLine1']
                  and mixed['addressLine2'] == 'M601桌面本次人工修改中转地址',
                  'site UI saves distinct scoped groups with a manually adjusted Bureau snapshot')
            unchanged = f.call('GET', API + '/bureaus/' + bureau['id'], label='read dedicated directory after UI snapshot edit')
            check(unchanged == bureau, 'editing this physical parcel never writes back to the formal Bureau')
            await shot('site-complete-bureau')

        else:
            mixed_id = f.saved['siteParcels'][0]
            direct_id = next(value for value in f.saved['resources']['parcels'] if value != mixed_id)
            direct = f.get('parcels', direct_id)
            mixed = f.get('parcels', mixed_id, site=True)

        if not finish_from:
            stage = 'partial view and full-parcel management jump'
            page = await observe(operator, 'operator-A-only')
            await page.goto(parcel_url(mixed))
            await page.get_by_text('仅显示本实例有权内容', exact=True).wait_for()
            await page.get_by_text('M601桌面本次人工修改中转地址', exact=True).wait_for()
            body = await page.locator('body').inner_text()
            foreign = next(row for row in mixed['groups'] if row['callsignId'] == f.saved['scopes'][1])
            check(all(value not in body for value in [foreign['groupId'], *foreign['cardIds'], 'ui-b-hidden@example.invalid'])
                  and 'M601桌面本次人工修改中转地址' in body, 'scoped UI shows common physical contact while foreign groups, emails and Cards remain absent')
            check(await button('编辑收件资料与组邮箱').count() == await button('向此包裹追加卡片').count() == await button('确认完成投递').count() == 0,
                  'ordinary partial view exposes no whole-parcel mutation controls')
            await shot('operator-partial')
            page = await observe(admin, 'superuser-partial')
            await page.goto(parcel_url(mixed))
            await button('查看整包并办理').wait_for()
            check(await button('编辑收件资料与组邮箱').count() == 0, 'even superuser scoped view directs whole-parcel management to the complete site view')
            await shot('superuser-partial-jump')
            await button('查看整包并办理').click()
            await button('编辑收件资料与组邮箱').wait_for()
            await button('退回制卡 · ' + direct_eye['cardId']).click()
            await action('POST', f.path('parcels', mixed['parcelId'], site=True) + '/return-card', button('确认退回制卡').click)
            await page.goto(card_url(direct_eye, edit=True))
            counterpart = page.get_by_label('对方完整呼号 *', exact=True)
            await expect(counterpart).to_be_enabled()
            check(await counterpart.get_attribute('readonly') is not None and not await counterpart.is_disabled(),
                  'direct-source eye Card counterpart call is readonly while other editable Card fields remain available')
            await shot('eye-call-readonly')

            stage = 'blocked instance still provides authorized existing Card continuation'
            state = f.call('GET', API + '/instance-governance/' + f.saved['scopes'][0], admin=True, label='read only this browser A governance')
            f.call('PUT', API + '/instance-governance/' + f.saved['scopes'][0] + '/block',
                   {'version': state['version'], 'blocked': True}, admin=True, label='block only this fresh browser instance')
            f.saved['browserBlocked'] = True
            page = await observe(operator, 'blocked-existing-card')
            await page.goto(card_url(a[5], edit=True))
            counterpart = page.get_by_label('对方完整呼号', exact=True)
            await expect(counterpart).to_be_enabled()
            check(await counterpart.get_attribute('readonly') is not None and not await counterpart.is_disabled(),
                  'blocked Card context retains edit capability with an immutable QSL counterpart call')
            await expect(page.get_by_label('本次我方完整呼号', exact=True)).to_be_enabled()
            await shot('blocked-qsl-call-readonly')
            await button('返回卡片详情').click()
            await button('确认完成制卡').wait_for()
            await page.get_by_text('此实例已封锁，已有卡片按当前授权续办', exact=True).wait_for()
            await shot('blocked-card-context')
            await button('确认完成制卡').click()
            await choose('实际制作方式 *', '手写')
            completed = await action('POST', f.path('cards', a[5]['cardId']) + '/complete', button('已制作，确认完成').click)
            check(completed['stage'] == 'MADE', 'authorized operator completes an existing Card through the blocked instance UI')
            await button('打包此卡片').wait_for()
            await page.reload()
            await button('打包此卡片').wait_for()
            check(True, 'browser refresh retains blocked Card context and continuation actions')
            await page.goto(BASE + '/console/qsl-cards/records?callsignId=' + f.saved['scopes'][0])
            await button('选择卡款与批次').click()
            await page.get_by_text('无权访问', exact=True).first.wait_for()
            await page.get_by_text(a[5]['cardId'], exact=True).first.wait_for()
            check(True, 'optional blocked stock lookup failure leaves Card records and instance context usable')
            await shot('blocked-optional-stock-panel')

            stage = 'visible-scope status filters and instance switching'
            page = await observe(owner, 'owner-visible-query')
            await page.goto(BASE + '/console/qsl-cards/parcels?callsignId=' + f.saved['scopes'][0])
            await choose('路线', '个人直邮')
            await choose('投递状态', '已投递')
            await choose('可见组收件状态', '全部确认')
            await page.get_by_label('接收主呼号（精确）', exact=True).fill(X)
            today = datetime.now(timezone.utc).date().isoformat()
            await page.get_by_label('创建日期起（UTC）', exact=True).fill(today)
            await page.get_by_label('创建日期止（UTC）', exact=True).fill(today)
            async with page.expect_response(lambda response: response.request.method == 'GET' and urlsplit(response.url).path == f.path('parcels') and 'received=ALL' in response.url) as filtered:
                await button('查询').click()
            check((await filtered.value).status == 200, 'actual filtered list GET succeeds')
            await page.get_by_text(direct['parcelId'], exact=True).wait_for()
            check(await page.get_by_text(mixed['parcelId'], exact=True).count() == 0,
                  'combined route, dispatch, visible receipt, main-call and UTC date filters narrow the actual list')
            await shot('visible-state-query')
            await page.locator('select').first.select_option(f.saved['scopes'][1])
            await page.get_by_text(mixed['parcelId'], exact=True).wait_for()
            query = parse_qs(urlsplit(page.url).query)
            check(query == {'callsignId': [f.saved['scopes'][1]]}
                  and await page.get_by_text(direct['parcelId'], exact=True).count() == 0,
                  'native instance switch drops the old instance filters and shows only the new visible parcel scope')
            await shot('switched-instance')
        else:
            stage = 'targeted return modal lifecycle on the final ordinary package'
            completed = f.get('cards', a[5]['cardId'])
            check(completed['stage'] == 'MADE', 'the previously completed blocked Card survives ordinary-package restart')
            page = await observe(admin, 'return-modal-regression')
            await admin.tracing.start(screenshots=True, snapshots=True, sources=True)
            traced_contexts.append((admin, 'return-modal'))
            await page.goto(parcel_url(mixed, site=True))
            await page.get_by_text('M601桌面本次人工修改中转地址', exact=True).wait_for()
            target_card = next((card for card in (a[3], b[0]) if any(card['cardId'] in row['cardIds'] for row in mixed['groups'])), None)
            check(target_card is not None, 'targeted return selects only a recorded remaining fixture Card, never replays completed business')
            await button('退回制卡 · ' + target_card['cardId']).click()
            inject_return_abort = True
            await button('确认退回制卡').click()
            await page.get_by_text('退回请求结果未知，原卡片、版本和请求身份已冻结', exact=True).wait_for()
            await expect(button('取消')).to_be_disabled()
            check(len(injected_aborts) == 1, 'browser-only transport abort reaches no server mutation and preserves the original frozen modal request')
            await shot('unknown-return-frozen')
            stage = 'unknown return request remains reopenable after Escape and X'
            await button('重试原退回请求').focus()
            await button('重试原退回请求').press('Escape')
            await expect(page.get_by_role('dialog').filter(has_text='将卡片退回制卡')).to_be_hidden()
            check(await button('重新打开原退回请求').count() == 1,
                  'after Escape hides the host modal the main Card panel still offers the same frozen request')
            await button('重新打开原退回请求').click()
            await button('重试原退回请求').wait_for()
            dialog = page.get_by_role('dialog').filter(has_text='将卡片退回制卡')
            await dialog.locator('.modal-header-actions span').click()
            await expect(dialog).to_be_hidden()
            await button('重新打开原退回请求').click()
            await button('重试原退回请求').wait_for()
            check(len(writes) == 1, 'Escape, X and explicit reopen keep the original request without another mutation attempt')
            stage = 'targeted return modal lifecycle on the final ordinary package'
            await action('POST', f.path('parcels', mixed['parcelId'], site=True) + '/return-card', button('重试原退回请求').click)
            check(writes[-2]['body'] == writes[-1]['body'], 'retry submits exactly the same Card, versions and request identity after an unknown transport result')
            await expect(page.get_by_role('dialog').filter(has_text='将卡片退回制卡')).to_be_hidden()
            await page.get_by_text(target_card['cardId'], exact=True).first.wait_for()
            await page.get_by_text('已退空历史组 · ' + X, exact=True).wait_for()
            await page.get_by_text('M601桌面本次人工修改中转地址', exact=True).wait_for()
            check(True, 'successful return closes the host modal before refreshing the stable parent detail and renders the empty historical group')
            await shot('stable-return-modal-history')
            await page.reload()
            await page.get_by_text('已退空历史组 · ' + X, exact=True).wait_for()
            await page.get_by_text('M601桌面本次人工修改中转地址', exact=True).wait_for()
            check(True, 'returned group history and common contact remain readable after page refresh')
            mixed = f.get('parcels', mixed['parcelId'], site=True)
            check(mixed['returnTask']['cardId'] == target_card['cardId'] and mixed['returnTask']['completed'], 'the new targeted return persists its own completed task without repeating previous returns')
            page = await observe(operator, 'ordinary-blocked-readback')
            await page.goto(card_url(a[5]))
            await button('打包此卡片').wait_for()
            await page.get_by_text('此实例已封锁，已有卡片按当前授权续办', exact=True).wait_for()
            check(True, 'ordinary-package restart preserves blocked Card context and current continuation actions')
            await shot('ordinary-blocked-card-readback')
            public = await browser.new_context(viewport={'width': 375, 'height': 900}, locale='zh-CN')
            contexts.append(public)
            public_page = await observe(public, 'ordinary-public-readback')
            row = f.saved['publicReceipts'][0]
            access = row['body']
            async def readonly_public(route):
                req = route.request
                allowed = req.method == 'POST' and urlsplit(req.url).path == PUBLIC + '/view' and req.post_data_json == access
                if allowed: await route.continue_()
                else:
                    errors.append({'kind': 'public-readback-write-refused'})
                    await route.abort()
            await public.route('**' + PUBLIC + '/**', readonly_public)
            link = BASE + PUBLIC + '#' + '/'.join(access[key] for key in ('parcelId', 'groupId', 'token'))
            async with public_page.expect_response(lambda response: urlsplit(response.url).path == PUBLIC + '/view') as reread:
                await public_page.goto(link)
            response = await reread.value
            check(response.status == 200 and await response.json() == row['confirmed'], 'anonymous GET-page plus view-only POST preserves the original confirmed group after restart and blocking')
            await public_page.get_by_text(re.compile('已确认收到')).wait_for()
            check(await public_page.evaluate('document.documentElement.scrollWidth <= window.innerWidth'), 'the retained 375px public confirmation still has no horizontal overflow')
            await shot('ordinary-public-375-readback', public_page)
            page = await observe(owner, 'ordinary-group-selection')
        stage = 'ordinary package clears removed draft group selection'
        await page.goto(f'{BASE}/console/qsl-cards/packing?callsignId={f.saved["scopes"][0]}&cardId={a[2]["cardId"]}')
        await expect(page.get_by_label('最终接收主呼号 *', exact=True)).to_have_value('JA1M601Y')
        await button('新建另一接收人组').click()
        await expect(page.get_by_label('最终接收主呼号 *', exact=True)).to_have_count(2)
        await button('移除此组本次选择').nth(1).click()
        choice = page.locator('label').filter(has_text=re.compile('^选入的本次确认组$')).locator('..')
        await expect(choice.get_by_text('JA1M601Y · 已选 1 张', exact=True)).to_be_visible()
        check(True, 'removing the selected draft group switches to the remaining same-instance group label instead of a stale UUID')
        await shot('final-remove-selected-group')
        await button('移除此组本次选择').click()
        await expect(page.get_by_label('最终接收主呼号 *', exact=True)).to_have_count(0)
        check(not re.search(r'[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}', await choice.inner_text()), 'the empty group selector contains no stale UUID')
        check(True, 'removing the last draft group leaves a clean empty selection without a dangling group identity')
        f.saved['browserResults'] = {'direct': direct, 'mixed': mixed, 'completed': completed}
        f.saved['browserComplete'] = True
        classify_host_errors()
        check(not errors, 'zero application console errors and page exceptions')
        check(all(row['allowed'] for row in writes), 'every browser write stays inside this fresh dedicated fixture')
    except Exception as error:
        report['failure'] = {'stage': stage, 'type': type(error).__name__}
        save_private()
        write_json(private.with_name(private.stem + '-failure.json'), {'stage': stage, 'error': str(error)})
        if page:
            try:
                await shot('failure')
            except Exception:
                report['failureScreenshotUnavailable'] = True
        print('FAIL:', stage, type(error).__name__, flush=True)
    finally:
        for traced, label in traced_contexts:
            await traced.tracing.stop(path=str(ROOT / '.dev' / f'm6-01-browser-{run}-{label}.zip'))
        for context in contexts:
            await context.close()
        if browser:
            await browser.close()
        if playwright:
            await playwright.stop()
        classify_host_errors()
        save_private()
    report.update(passed='failure' not in report and not errors, testCount=len(checks),
                  uiWriteCount=len(writes), applicationConsoleErrorCount=sum(row['kind'] == 'console' for row in errors),
                  pageExceptionCount=sum(row['kind'] == 'pageerror' for row in errors),
                  unexpectedHttpCount=sum(row['kind'] == 'unexpected-http' for row in errors),
                  expectedUnavailableHttpCount=sum(row['kind'] == 'expected-http' for row in network),
                  browserNetworkConsoleCount=sum(row['kind'] == 'console' for row in network),
                  hostUpdateConsoleErrorCount=len(host_console), hostUpdateFailedRequests=host_requests,
                  injectedTransportAbortCount=len(injected_aborts),
                  finishedAt=datetime.now(timezone.utc).isoformat())
    write_json(evidence, report)
    print('REPORT:', str(evidence.relative_to(ROOT)), flush=True)
    return 0 if report['passed'] else 1


if __name__ == '__main__':
    sys.stdout.reconfigure(encoding='utf-8')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--run', required=True)
    parser.add_argument('--expected-version', required=True)
    parser.add_argument('--finish-from', help='one targeted return modal regression plus readonly restart and draft-selection checks')
    parser.add_argument('--continue-from', help='continue remaining checks using two earlier own UI-created parcels')
    parser.add_argument('--pool-from', help='reuse only a complete private browser source pool that made zero UI writes')
    args = parser.parse_args()
    raise SystemExit(asyncio.run(main(args.run, args.expected_version, args.pool_from, args.continue_from, args.finish_from)))
