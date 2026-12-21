"""Check the default Halo editor on a local test site. Creates one post and one page draft."""
import argparse
import http.cookiejar
import time
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

from playwright.sync_api import expect, sync_playwright


CARDS = [
    ('QSL 查询卡片', '[qsl-card]'),
    ('QSL 签收卡片', '[qsl-receipt-card]'),
    ('线上换卡申请卡片', '[qsl-online-exchange-card]'),
    ('线下换卡确认卡片', '[qsl-offline-exchange-card]'),
]
PREFILL = '[qsl-online-exchange-card callSign="BA1XYZ" remarks="A+B & C"]'
LEGACY = '[qsl-online-exchange-card cardId="C1002"]'
PLAIN = '普通文字 [qsl-card-extra] 保持不变'


def check_editor(context, base, section, output):
    page = context.new_page()
    errors = []
    page.on('pageerror', lambda error: errors.append(str(error)))
    page.goto(f'{base}/console/{section}/editor', wait_until='domcontentloaded')
    editor = page.locator('.ProseMirror[contenteditable=true]').first
    editor.wait_for()
    page.reload(wait_until='domcontentloaded')
    editor.wait_for()
    label = '文章' if section == 'posts' else '独立页面'
    page.get_by_placeholder('请输入标题').first.fill(f'QSL 短码验收 · {label}')
    editor.locator('p').first.click()
    page.keyboard.insert_text('短码验收')
    previews = editor.locator('.qsl-shortcode-preview')

    def next_line():
        page.keyboard.press('Control+End')
        page.keyboard.press('Enter')

    for index, (title, _) in enumerate(CARDS):
        next_line()
        if section == 'posts':
            page.keyboard.type('/qsl', delay=75)
        else:
            page.get_by_role('button', name='插入内容', exact=True).click()
        for name, _ in CARDS:
            expect(page.get_by_text(f'插入 {name}', exact=True).last).to_be_visible()
        if output and index == 0:
            page.screenshot(path=output / f'{section}-menu.png')
        page.get_by_text(f'插入 {title}', exact=True).last.click()
        expect(page.get_by_text(f'插入 {title}', exact=True).last).to_be_hidden()
        expect(previews).to_have_count(index + 1)
        expect(previews.last).to_contain_text(title)
        expect(editor.locator('.qsl-shortcode-source').last).to_have_css('font-size', '0px')

    expect(previews.last).to_contain_text('暂未开放')
    previews.nth(1).get_by_role('button').click()
    expect(previews).to_have_count(3)
    expect(editor).not_to_contain_text(CARDS[1][0])
    page.keyboard.press('Control+z')
    expect(previews).to_have_count(4)

    for text in [PREFILL, LEGACY, PLAIN]:
        next_line()
        page.keyboard.insert_text(text)
    expect(previews).to_have_count(6)
    # Halo debounces editor updates and may already have created the draft by autosave.
    page.wait_for_timeout(750)
    save = page.get_by_role('button', name='保存', exact=True).first
    expect(save).to_be_enabled()
    save.click()
    page.wait_for_url('**/editor?*name=*')
    name = parse_qs(urlsplit(page.url).query)['name'][0]
    resource = section.replace('-', '')
    url = f'{base}/apis/api.console.halo.run/v1alpha1/{resource}/{name}/head-content'
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        response = context.request.get(url, fail_on_status_code=True)
        html = response.json()['content']
        if PLAIN in html:
            assert 'qsl-shortcode-preview' not in html and '/qsl' not in html
            break
        page.wait_for_timeout(300)
    else:
        raise AssertionError('Draft has not persisted the last paragraph')
    page.reload(wait_until='domcontentloaded')
    editor.wait_for()
    expect(previews).to_have_count(6)
    expect(previews.nth(4)).to_contain_text('BA1XYZ')
    expect(previews.last).to_contain_text('链接已停用')
    expect(editor).to_contain_text(PLAIN)
    expect(editor.locator('.qsl-shortcode-source')).to_have_text(
        [code for _, code in CARDS] + [PREFILL, LEGACY])
    if output:
        page.screenshot(path=output / f'{section}-reopen.png')
    page.close()
    if errors:
        raise AssertionError(errors)
    print(f'PASS {section} {name}', flush=True)


def run(args):
    base = f'http://127.0.0.1:{args.port}'
    jar = http.cookiejar.LWPCookieJar(args.cookies)
    jar.load(ignore_discard=True)
    if args.output:
        args.output.mkdir(parents=True, exist_ok=True)
    with sync_playwright() as pw:
        browser = pw.chromium.launch(channel='msedge')
        context = browser.new_context(locale='zh-CN', viewport={'width': 1366, 'height': 856})
        context.add_cookies([dict(name=c.name, value=c.value, url=base)
                             for c in jar if c.domain == '127.0.0.1'])
        context.route('**/*', lambda r: r.continue_() if r.request.url.startswith(base + '/') else r.abort())
        context.set_default_timeout(45000)
        for section in ['posts', 'single-pages']:
            check_editor(context, base, section, args.output)
        browser.close()


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--port', type=int, required=True)
    parser.add_argument('--cookies', required=True)
    parser.add_argument('--output', type=Path)
    run(parser.parse_args())
