"""Native Halo audit settings UI on 8091; finite test policy cannot expire any real shard."""
import asyncio
from contextlib import redirect_stdout
from datetime import datetime, timezone
import http.cookiejar
import io
import json
from playwright.async_api import async_playwright, expect
from m0_smoke import API, BASE, ROOT, STATE, request
from m5_03_smoke import write_json


async def main():
    state = json.loads(STATE.read_text(encoding='utf-8'))
    assert state['base'] == BASE == 'http://127.0.0.1:8091'
    admin = state['admin']
    path = API + '/audit/retention'
    stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
    checks, errors, shots = [], [], []

    def read():
        with redirect_stdout(io.StringIO()):
            status, value = request('GET', path, user=admin)
        assert status == 200
        return value

    def check(ok, name):
        checks.append({'check': name, 'passed': bool(ok)})
        assert ok, name

    async def until(predicate):
        for _ in range(40):
            value = read()
            if predicate(value):
                return value
            await asyncio.sleep(0.25)
        raise AssertionError('settings result not observed')

    async def capture(page, name):
        target = ROOT / 'docs/delivery/evidence' / f'm6-04-{stamp}-{name}.png'
        await page.screenshot(path=str(target), full_page=True)
        shots.append(target.name)

    passed = False
    before = read()
    check(before['policy']['mode'] == 'FOREVER', 'starts from permanent retention')
    jar = http.cookiejar.LWPCookieJar(str(ROOT / '.dev' / (admin['name'] + '.cookies')))
    jar.load(ignore_discard=True)
    try:
        async with async_playwright() as p:
            browser = await p.chromium.launch(channel='msedge', headless=True)
            context = await browser.new_context(viewport={'width': 1440, 'height': 1100}, locale='zh-CN')
            await context.add_cookies([{'name': c.name, 'value': c.value, 'domain': c.domain,
                                       'path': c.path, 'secure': c.secure} for c in jar])
            page = await context.new_page()
            page.on('pageerror', lambda error: errors.append(str(error)))
            await page.goto(BASE + '/console/qsl-audit', wait_until='networkidle')
            await expect(page.get_by_text('审计保留与清理', exact=True)).to_be_visible()
            mode_input = page.locator('.formkit-wrapper').filter(has=page.get_by_text('保留方式', exact=True))
            await expect(mode_input).to_contain_text('永久保留')
            check(True, 'native overview settings load with permanent default')
            await mode_input.locator('input').click()
            await page.get_by_text('按天保留', exact=True).click()
            await page.get_by_label('保留天数（含今天）').fill('0')
            await page.get_by_role('button', name='预览并保存', exact=True).click()
            await expect(page.get_by_text('请填写大于零的整数天数。')).to_be_visible()
            check(read() == before, 'invalid input does not save or delete')
            await page.get_by_label('保留天数（含今天）').fill('7')
            await page.get_by_role('button', name='预览并保存', exact=True).click()
            await expect(page.get_by_text('确认审计保留策略', exact=True)).to_be_visible()
            await capture(page, 'preview')
            await page.get_by_role('button', name='取消', exact=True).click()
            check(read() == before, 'cancelled finite policy preview leaves live policy unchanged')
            # Verify there are no eligible live shards before temporarily exercising cleanup.
            status, safe_preview = request('POST', path + '/preview', {'mode': 'DAYS', 'days': 36500}, user=admin)
            check(status == 200 and safe_preview['expiredDocuments'] == 0, 'safe UI test policy has zero expiry candidates')
            await page.get_by_label('保留天数（含今天）').fill('36500')
            await page.get_by_role('button', name='预览并保存', exact=True).click()
            await expect(page.get_by_text('确认审计保留策略', exact=True)).to_be_visible()
            await page.get_by_role('button', name='确认保存', exact=True).click()
            saved = await until(lambda value: value['policy']['mode'] == 'DAYS' and not value['auditPending'])
            check(saved['policy']['days'] == 36500 and saved['keepFrom'] == safe_preview['keepFrom'], 'confirmed finite policy persists with safe cutoff')
            await page.get_by_role('button', name='立即检查并清理', exact=True).click()
            await expect(page.get_by_role('button', name='确认清理', exact=True)).to_be_visible()
            async with page.expect_response(lambda response: response.url.endswith('/audit/retention/cleanup') and response.request.method == 'POST') as cleanup_response:
                await page.get_by_role('button', name='确认清理', exact=True).click()
            response = await cleanup_response.value
            check(response.status == 200, f'manual cleanup response: {response.status}, {await response.text() if response.status != 200 else "OK"}')
            cleared = await until(lambda value: (value.get('lastCleanup') or {}).get('status') == 'COMPLETED' and not value['auditPending'])
            check(cleared['lastCleanup']['deletedDocuments'] == 0, 'manual cleanup completes without deleting a live shard')
            check(cleared['updatedAt'] == saved['updatedAt'] and cleared['updatedBy'] == saved['updatedBy'], 'cleanup preserves policy business modification fields')
            await mode_input.locator('input').click()
            await page.get_by_text('永久保留', exact=True).click()
            await page.get_by_role('button', name='预览并保存', exact=True).click()
            await page.get_by_role('button', name='确认保存', exact=True).click()
            await until(lambda value: value['policy']['mode'] == 'FOREVER' and not value['auditPending'])
            await expect(mode_input).to_contain_text('永久保留')
            await expect(page.get_by_role('button', name='预览并保存', exact=True)).to_be_enabled()
            await expect(page.get_by_role('button', name='立即检查并清理', exact=True)).to_be_disabled()
            check(True, 'permanent policy restored and manual cleanup disabled')
            await capture(page, 'settings')
            await page.get_by_text('查看全站系统日志', exact=True).click()
            await page.get_by_label('资源类型（准确名称）').fill('AuditRetention')
            await page.get_by_role('button', name='查询', exact=True).click()
            await expect(page.get_by_text('UPDATE_POLICY', exact=True).first).to_be_visible()
            await expect(page.get_by_text('CLEANUP', exact=True).first).to_be_visible()
            check(True, 'policy and cleanup actions visible through occurrence-date audit query')
            await capture(page, 'audit')
            check(not errors, 'no browser page errors during dynamic modal and form interactions')
            await browser.close()
        passed = True
    finally:
        # Restore only this known safe test policy if a browser assertion interrupts the flow.
        latest = read()
        if latest['policy']['mode'] == 'DAYS' and latest['policy']['days'] == 36500:
            with redirect_stdout(io.StringIO()):
                status, _ = request('PUT', path, {'version': latest['version'], 'previewDate': latest['today'],
                    'policy': {'mode': 'FOREVER', 'days': None}}, user=admin)
            check(status == 200, 'safe test policy restored after interrupted UI run')
        write_json(ROOT / 'docs/delivery/evidence' / f'm6-04-browser-{stamp}.json',
            {'passed': passed, 'checkCount': len(checks), 'checks': checks, 'pageErrors': errors, 'screenshots': shots})
        print('M604 browser', 'PASS' if passed else 'FAIL', len(checks), flush=True)


if __name__ == '__main__':
    asyncio.run(main())
