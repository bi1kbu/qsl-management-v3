"""Check layout against a local Halo test instance with a default activity and at least one QSO.

Supply its admin LWP cookie file and callsignId. No business records are submitted.
"""
import argparse
import http.cookiejar
from urllib.parse import urlencode

from playwright.sync_api import expect, sync_playwright


VIEWPORTS = [(320, 740), (390, 844), (768, 1024), (1366, 768), (1920, 1080)]
PAGES = {
    'contacts/new': '[aria-label="录入设置"]',
    'contacts/records': '.qsl-data-table tbody tr',
    'contacts/activities/new': '.qsl-data-table',
    'reference/profiles': '.qsl-list-header',
    'cards/records': '.qsl-list-filter-bar',
    'cards/stock': '.qsl-list-header',
    'eyeball/preissued': '.card-body',
    'received/new': 'input[type="date"]',
    'team': '[aria-label="实例概况"]',
    'team/instances': '.entity-end',
    'audit/logs': '.qsl-list-filter-bar',
    'system-settings/backup': 'input[type="file"]',
    'manual': 'article',
}


def check_bounds(page, name):
    # Halo clips overflowing card bodies. Measuring the document alone misses hidden controls.
    clipped = page.evaluate("""() => {
        const nodes = document.querySelectorAll(
            'main, .card-header, .card-body, .card-footer, .modal-header-title, .modal-body, ' +
            '.qsl-list-toolbar, .qsl-pagination, .qsl-batch-actions, .entity-end'
        )
        return [...nodes].filter(el => el.clientWidth && el.scrollWidth > el.clientWidth + 1)
            .map(el => [el.className, el.clientWidth, el.scrollWidth])
    }""")
    if clipped:
        raise AssertionError((name, page.viewport_size, clipped))


def check_entry(page, width):
    choices = page.get_by_role('group', name='录入设置').locator('button, select')
    expect(choices).to_have_count(4)
    rows = choices.evaluate_all("els => els.map(el => Math.round(el.getBoundingClientRect().top))")
    if not (rows[0] == rows[1] and rows[2] == rows[3] and
            (rows[0] < rows[2] if width < 640 else rows[0] == rows[2])):
        raise AssertionError(('录入设置', width, rows))
    if width != 320:
        return
    page.get_by_label('堆叠模式').select_option(label='堆叠开启')
    page.get_by_label('收起录入设置').click()
    toggle = page.get_by_label('展开录入设置')
    clear = page.get_by_role('button', name='清空', exact=True)
    expect(clear).to_be_visible()
    box = toggle.bounding_box()
    if box['y'] + box['height'] > clear.bounding_box()['y']:
        raise AssertionError('展开录入设置遮挡了呼号堆叠操作')
    toggle.click()
    expect(page.get_by_label('堆叠模式')).to_have_value('true')
    page.get_by_label('堆叠模式').select_option(label='堆叠关闭')


def check_records(page):
    scroll = page.locator('.qsl-table-scroll').first
    moved = scroll.evaluate("""el => {
        el.scrollLeft = el.scrollWidth
        const moved = el.scrollLeft
        el.scrollLeft = 0
        return moved
    }""")
    if not moved:
        raise AssertionError('窄屏通联表无法横向滚动')
    for label in ['按活动筛选', '导入导出', '批量编辑', '批量建卡']:
        page.get_by_role('button', name=label, exact=True).click()
        expect(page.locator('.modal-body').first).to_be_visible()
        page.wait_for_load_state('networkidle')
        check_bounds(page, label)
        page.keyboard.press('Escape')
        expect(page.locator('.modal-body').first).not_to_be_visible()
    search = page.get_by_role('searchbox', name='搜索对方呼号、波段或模式')
    search.fill('NO-MATCH-NARROW-SCREEN')
    search.press('Enter')
    expect(page.get_by_text('没有符合条件的通联', exact=True)).to_be_visible()
    check_bounds(page, '空查询结果')
    search.fill('')
    search.press('Enter')
    expect(page.locator('.qsl-data-table tbody tr').first).to_be_visible()


def check_public_design(browser, base):
    # Use synthetic read responses so the site can keep applications closed.
    page = browser.new_page(viewport=dict(width=320, height=740))
    page.route('**/public-applications/entry', lambda r: r.fulfill(json={
        'callsignId': 'fixture', 'call': 'BY1ABC', 'verificationRequired': False,
        'maxEyeballDesigns': 2,
    }))
    name = 'BY1ABC20261217SPECIALCALLSIGN'
    page.route('**/public-applications/designs', lambda r: r.fulfill(json={
        'items': [{'ref': 'one', 'name': name, 'available': 10, 'capacity': 1}],
    }))
    for embed in (0, 1):
        page.goto(f'{base}/apis/api.qsl.halo.run/v1alpha1/public-applications/online?embed={embed}')
        expect(page.get_by_text(name, exact=True)).to_be_visible()
        check_bounds(page, f'线上换卡 embed={embed}')
    page.close()
    print('PASS public-applications/online (fixture)', flush=True)


def run(args):
    base = f'http://127.0.0.1:{args.port}'
    jar = http.cookiejar.LWPCookieJar(args.cookies)
    jar.load(ignore_discard=True)
    with sync_playwright() as pw:
        browser = pw.chromium.launch(channel='msedge')
        context = browser.new_context(locale='zh-CN', timezone_id='America/Los_Angeles')
        context.add_cookies([dict(name=c.name, value=c.value, url=base)
                             for c in jar if c.domain == '127.0.0.1'])
        # Routing disables the browser cache for the entire check, including the first reload.
        context.route('**/*', lambda r: r.continue_() if r.request.url.startswith(base + '/') else r.abort())
        page = context.new_page()
        errors = []
        page.on('pageerror', lambda error: errors.append(str(error)))
        for route, ready in PAGES.items():
            query = urlencode({'callsignId': args.callsign_id})
            page.goto(f'{base}/console/qsl-{route}?{query}', wait_until='networkidle')
            if route == 'contacts/new':
                page.reload(wait_until='networkidle')
            expect(page.locator(ready).first).to_be_visible()
            for width, height in VIEWPORTS:
                page.set_viewport_size(dict(width=width, height=height))
                page.evaluate('() => new Promise(r => requestAnimationFrame(() => requestAnimationFrame(r)))')
                check_bounds(page, route)
                if route == 'contacts/new':
                    check_entry(page, width)
                if route == 'contacts/records' and width == 320:
                    check_records(page)
            print('PASS', route, flush=True)
        check_public_design(browser, base)
        browser.close()
        if errors:
            raise AssertionError(errors)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--port', type=int, required=True)
    parser.add_argument('--cookies', required=True)
    parser.add_argument('--callsign-id', required=True)
    run(parser.parse_args())
