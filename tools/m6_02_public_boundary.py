"""Read-only transport and invalid-link UI checks against the frozen M602 fixture."""

import argparse
from datetime import datetime, timezone
import json
import sys
from urllib.error import HTTPError
from urllib.request import Request, urlopen

from playwright.sync_api import sync_playwright, expect
from m0_smoke import BASE, ROOT
from m5_03_smoke import write_json


def main(run):
    assert run.startswith('m602-') and '/' not in run and '\\' not in run
    fixture = ROOT / '.dev' / f'm6-01-{run}-fixture.json'
    original = fixture.read_bytes()
    data = json.loads(original.decode('utf-8'))
    assert data['complete'] and data['base'] == BASE == 'http://127.0.0.1:8091'
    body = data['publicReceipts'][0]['body']
    checks = []

    def check(ok, label):
        checks.append({'check': label, 'passed': bool(ok)})
        assert ok, label

    def request(path, payload=None):
        req = Request(BASE + '/apis/api.qsl.halo.run/v1alpha1/receipt' + path,
                      data=payload, headers={'Content-Type': 'application/json'})
        try:
            response = urlopen(req, timeout=30)
        except HTTPError as error:
            response = error
        with response:
            return response.status, response.headers, response.read().decode('utf-8')

    try:
        for row in data['publicReceipts']:
            access = row['body']
            parcel = next(v for v in data['snapshot'].values() if v.get('parcelId') == access['parcelId']
                          and any(g['groupId'] == access['groupId'] for g in v.get('groups', [])))
            expected = next(g for g in parcel['groups'] if g['groupId'] == access['groupId'])
            status, _, text = request('/view', json.dumps(access).encode('utf-8'))
            value = json.loads(text)
            check(status == 200 and {c['cardId'] for c in value['cards']} == set(expected['cardIds'])
                  and value['recipientCallsign'] == expected['recipientCallsign']
                  and value['senderCallsign'] == expected['senderCallsign'],
                  'public Card membership exactly matches its persisted active group and excludes removed or other-group Cards')
        status, headers, _ = request('')
        check(status == 200 and headers.get('Cache-Control') == 'no-store'
              and headers.get('Referrer-Policy') == 'no-referrer'
              and "frame-ancestors 'none'" in headers.get('Content-Security-Policy', ''),
              'public page transport prevents caching, referrer leakage and framing')
        for raw in (b'', b'{broken', b'[]'):
            status, headers, text = request('/confirm', raw)
            check(status == 400 and json.loads(text)['status'] == 400,
                  'malformed anonymous confirmation is rejected before any business action')
        for changes in ({'token': '!' * 43}, {'groupId': 'missing'}, {'token': None},
                        {'token': ''}, {'parcelId': 'missing'}, {'parcelId': 'x' * 129}):
            status, headers, text = request('/view', json.dumps({**body, **changes}).encode('utf-8'))
            check(status == 404 and json.loads(text) == {'status': 404, 'message': '此确认入口不可用'}
                  and headers.get('Cache-Control') == 'no-store'
                  and headers.get('Referrer-Policy') == 'no-referrer',
                  'invalid public capability returns only uncached generic failure')
        status, _, _ = request('/confirm')
        check(status == 404, 'GET cannot perform receipt confirmation')

        errors = []
        with sync_playwright() as pw:
            browser = pw.chromium.launch(channel='msedge', headless=True)
            context = browser.new_context(viewport={'width': 375, 'height': 812})
            page = context.new_page()
            page.on('pageerror', lambda e: errors.append(str(e)))
            page.goto(BASE + '/apis/api.qsl.halo.run/v1alpha1/receipt#incomplete')
            expect(page.locator('#message')).to_contain_text('请使用完整的专属链接')
            expect(page.locator('#content')).to_be_hidden()
            check(True, 'incomplete link shows no content or confirmation action')
            invalid = '/'.join((body['parcelId'], body['groupId'], '!' * 43))
            page.goto(BASE + '/apis/api.qsl.halo.run/v1alpha1/receipt#' + invalid)
            expect(page.locator('#message')).to_have_text('此确认入口不可用。')
            expect(page.locator('#content')).to_be_hidden()
            expect(page.locator('#retry')).to_be_hidden()
            check(page.evaluate('document.documentElement.scrollWidth <= innerWidth') and not errors,
                  'invalid capability has a clear 375px failure page without content, retries or script errors')
            page.screenshot(path=str(ROOT / 'docs/delivery/evidence/m6-02-public-invalid.png'), full_page=True)
            context.close()
            browser.close()
        check(fixture.read_bytes() == original, 'frozen fixture remains byte-identical')
    finally:
        target = ROOT / 'docs/delivery/evidence/m6-02-public-boundary.json'
        if target.exists():
            target = target.with_name(target.stem + '-' + datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ') + '.json')
        write_json(target, {
            'at': datetime.now(timezone.utc).isoformat(), 'checks': checks,
            'passed': len(checks) == 14 + len(data['publicReceipts']) and all(c['passed'] for c in checks),
            'checkCount': len(checks)})
    print('PASS:', len(checks), 'public boundary checks')


if __name__ == '__main__':
    sys.stdout.reconfigure(encoding='utf-8')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--run', required=True)
    main(parser.parse_args().run)
