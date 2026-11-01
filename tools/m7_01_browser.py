"""Desktop acceptance in new Edge contexts against the ordinary 8092 plugin."""

import asyncio
from datetime import datetime, timezone
import http.cookiejar
import json
import re

from playwright.async_api import async_playwright, expect

from m0_smoke import API, ROOT, request
from m6_05_lifecycle import target, wait_plugin
from m6_05_recovery import TARGET, write


async def main():
    target()
    wait_plugin(True, '3.0.0-m6.5.0')
    evidence = sorted((ROOT / 'docs/delivery/evidence').glob('m7-01-http-*.json'))[-1]
    assert json.loads(evidence.read_text(encoding='utf-8'))['passed'], 'latest HTTP fixture must pass first'
    fixture_path = ROOT / '.dev/m7-01' / evidence.stem.replace('m7-01-', '') / 'fixture.json'
    fixture = json.loads(fixture_path.read_text(encoding='utf-8'))
    assert fixture['base'] == TARGET
    scope = fixture['instances'][0]['callsignId']
    base = API + '/instances/' + scope
    stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')
    checks, errors, shots = [], [], []
    output = ROOT / 'docs/delivery/evidence'
    passed = False
    page = None

    def check(ok, name, ac):
        checks.append({'name': name, 'ac': ac, 'passed': bool(ok)})
        print(('PASS ' if ok else 'FAIL ') + name, flush=True)
        assert ok, name

    async def capture(name):
        path = output / ('m7-01-desktop-' + stamp + '-' + name + '.png')
        await page.screenshot(path=str(path), full_page=True)
        shots.append(path.name)

    async def context(browser, label):
        user = fixture['users'][label]
        status, _ = request('GET', base, user=user, base=TARGET)
        assert status == 200
        jar = http.cookiejar.LWPCookieJar(str(ROOT / '.dev' / ('m0-restore-' + user['name'] + '.cookies')))
        jar.load(ignore_discard=True)
        result = await browser.new_context(viewport={'width': 1440, 'height': 1000},
                                           locale='zh-CN', timezone_id='Asia/Shanghai')
        await result.add_cookies([{'name': c.name, 'value': c.value, 'domain': c.domain,
                                  'path': c.path, 'secure': c.secure} for c in jar])
        return result

    async with async_playwright() as p:
        browser = await p.chromium.launch(channel='msedge', headless=True)
        try:
            owner_context = await context(browser, 'owner')
            page = await owner_context.new_page()
            page.on('pageerror', lambda error: errors.append(str(error)))
            await page.goto(TARGET + '/console/qsl-contacts/new?callsignId=' + scope, wait_until='networkidle')
            await expect(page.get_by_role('button', name='保存通联', exact=True)).to_be_visible()
            for label, value in [('^本次我方完整呼号', 'BI1M701/P'), ('^对方完整呼号', 'BG1M7UI/P'),
                                 ('^通联日期（UTC）', '2026-11-01'), ('^开始时间（UTC）', '02:34:56'),
                                 ('^模式', 'SSB'), ('^波段$', '20m'),
                                 ('^我方通联地点（城市）$', '北京'), ('^对方通联地点$', '天津')]:
                await page.get_by_label(re.compile(label)).fill(value)
            await capture('qso-entry')
            async with page.expect_response(lambda r: r.request.method == 'POST' and r.url == TARGET + base + '/qsos') as response:
                await page.get_by_role('button', name='保存通联', exact=True).click()
            saved_response = await response.value
            qso = await saved_response.json()
            check(saved_response.status == 201 and qso['call'] == 'BG1M7UI/P',
                  '桌面录入表单保存真实QSO', ['AC-01', 'AC-18', 'AC-24'])
            await expect(page.get_by_text('通联已保存。', exact=True)).to_be_visible()
            await page.get_by_role('link', name='查看已保存通联 →', exact=True).click()
            await expect(page.get_by_text('BG1M7UI/P', exact=True)).to_be_visible()
            zone = page.get_by_role('group', name='时间显示时区')
            await expect(zone.get_by_role('button', name='UTC', exact=True)).to_have_attribute('aria-pressed', 'true')
            await capture('qso-detail-utc')
            await zone.get_by_role('button', name='本地时区', exact=True).click()
            await page.reload(wait_until='networkidle')
            await expect(page.get_by_role('group', name='时间显示时区').get_by_role('button', name='本地时区', exact=True)).to_have_attribute('aria-pressed', 'true')
            status, after = request('GET', base + '/qsos/' + qso['qsoId'], user=fixture['users']['owner'], base=TARGET)
            check(status == 200 and after == qso, '显示时区刷新保留且不修改UTC原记录', ['AC-18', 'AC-23'])
            await capture('qso-detail-local')
            reader_context = await context(browser, 'reader')
            page = await reader_context.new_page()
            page.on('pageerror', lambda error: errors.append(str(error)))
            await page.goto(TARGET + '/console/qsl-contacts/records?callsignId=' + scope, wait_until='networkidle')
            await expect(page.get_by_text('BG1M7UI/P', exact=True)).to_be_visible()
            await capture('reader-records')
            await page.get_by_role('button', name='导出日志', exact=True).click()
            await expect(page.get_by_text('导出通联日志', exact=True)).to_be_visible()
            await page.get_by_role('button', name='生成预览', exact=True).click()
            await expect(page.get_by_text('转换前／输出值（每页 10 条）', exact=True)).to_be_visible()
            acknowledgement = page.get_by_label('我已核对未输出字段及问题报告，确认本次导出仍可使用')
            if await acknowledgement.count():
                await acknowledgement.check()
            await capture('reader-export-preview')
            async with page.expect_download() as download_info:
                await page.get_by_role('button', name='下载文件', exact=True).click()
            download = await download_info.value
            destination = output / ('m7-01-desktop-' + stamp + '-sample.adi')
            await download.save_as(destination)
            exported = destination.read_bytes()
            check(exported.isascii() and b'BG1M7UI/P' in exported and b'BI1M701/P' in exported,
                  '共享只读用户通过页面预览并下载标准ASCII ADI', ['AC-01', 'AC-18', 'AC-19'])
            await page.get_by_role('button', name='关闭', exact=True).click()
            status, after = request('GET', base + '/qsos/' + qso['qsoId'], user=fixture['users']['reader'], base=TARGET)
            check(status == 200 and after == qso, '导出保留中文原文和原修改信息', ['AC-18', 'AC-23'])
            await page.goto(TARGET + '/console/qsl-contacts/new?callsignId=' + scope, wait_until='networkidle')
            await expect(page.get_by_text('当前业务无操作权限', exact=True)).to_be_visible()
            check(await page.get_by_role('button', name='保存通联', exact=True).count() == 0,
                  '只读直达录入页显示无操作权限', ['AC-15', 'AC-24'])
            await capture('reader-write-denied')
            check(not errors, '桌面主线无未处理JavaScript异常', ['AC-24'])
            passed = True
        finally:
            if not passed and page:
                await capture('failure')
                write(ROOT / '.dev/m7-01' / ('browser-' + stamp + '.json'),
                      {'pageText': await page.locator('body').inner_text(), 'errors': errors})
            write(output / ('m7-01-desktop-' + stamp + '.json'),
                  {'base': TARGET, 'passed': passed, 'viewport': {'width': 1440, 'height': 1000},
                   'checks': checks, 'screenshots': shots, 'javascriptErrorCount': len(errors)})
            await browser.close()


if __name__ == '__main__':
    asyncio.run(main())
