"""M6-02 confirmation-group acceptance, only on the existing isolated 8091 Halo.

Reuses the bounded M6-01 HTTP fixture helpers with a fresh m602-* run tag.
Private fixture names retain that helper's m6-01 prefix. Reports use m6-02.
No old fixture, native account, raw Extension or server fault is modified.
"""

import argparse
from copy import deepcopy
from datetime import datetime, timezone
import sys
from urllib.parse import urlencode

from m0_smoke import API, BASE, CONSOLE, ROOT, STATE
from m5_03_smoke import write_json
from m5_05_smoke import PUBLIC
from m6_01_smoke import (Fixture as PreviousFixture, action, add, command,
                        create_parcel, dispatch, grant, group, receipt, return_card, token)

X, Y = 'JA1M602X', 'JA1M602Y'


class Fixture(PreviousFixture):
    def call(self, method, target, *args, **kwargs):
        if method == 'GET' and '/audit?' in target:
            # Audit review is separate from blocked-instance Card continuation.
            kwargs['admin'] = True
        return super().call(method, target, *args, **kwargs)

    def finish(self, passed, error=None):
        if error:
            self.checks.append({'check': 'failure during ' + self.step, 'passed': False,
                                'errorType': type(error).__name__})
            print('FAIL:', self.step, type(error).__name__, flush=True)
        stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
        write_json(ROOT / '.dev' / f'm6-02-{self.run}-{self.mode}-{stamp}.json',
                   {'trace': self.trace, 'error': str(error) if error else None})
        write_json(ROOT / 'docs/delivery/evidence' / f'm6-02-{self.mode}-{self.run}-{stamp}.json', {
            'at': datetime.now(timezone.utc).isoformat(), 'passed': passed,
            'checkCount': len(self.checks), 'passedCheckCount': sum(row['passed'] for row in self.checks),
            'checks': self.checks})


def public(f, access, confirm=False, statuses=(200,), **extra):
    return f.call('POST', PUBLIC + ('/confirm' if confirm else '/view'), {**access, **extra},
                  statuses, 'M602 anonymous ' + ('confirm' if confirm else 'view'), public=True)


def unavailable_access(parcel, group_id):
    # No capability is issued before dispatch. This is an intentionally invalid
    # candidate, not a claim to have read a real token through protected storage.
    return {'parcelId': parcel['parcelId'], 'groupId': group_id, 'token': '!' * 43}


def pool(f):
    f.call('POST', CONSOLE + '/users', {**f.operator, 'displayName': 'M602 验证操作员',
           'email': f.operator['name'] + '@example.invalid', 'roles': ['qsl-management-operator']},
           (200, 201), 'provision only a fresh M602 operator', admin=True)
    cards, sources, batches = [[], []], [], []
    for index, calls in enumerate(([X, X, X, Y, Y], [X])):
        instance = f.call('POST', API + '/instances', {'requestId': token(), 'callsign': 'BI1M601'},
                          (201,), 'create distinct same-name instance for M602')
        f.saved['scopes'].append(instance['callsignId'])
        f.saved['instances'].append(instance)
        f.save()
        design = f.create('carddesigns', index, name='M602确认组卡款', purpose='BOTH',
                          qsoCapacity=1, enabled=True)
        batch = f.create('cardbatches', index, cardDesignId=design['cardDesignId'], name='M602库存',
                         totalQuantity=20, initialAvailable=20, enabled=True)
        batches.append(batch)
        for minute, call in enumerate(calls):
            qso = f.create('qsos', index, activityId=instance['defaultActivity']['activityId'],
                           qsoDate='2026-11-01', timeOn=f'10:{minute:02d}', stationCallsign='BI1M601/P',
                           call=call + '/P', mode='SSB', band='20m', myCity='我方私有地点',
                           qth='对方私有地点', address='不可公开的通信地址')
            sources.append(qso)
            card = f.create('cards', index, batchId=batch['batchId'], qsoIds=[qso['qsoId']])
            cards[index].append(action(f, card, 'complete'))
        if index == 0:
            exchange = f.create('eyeball-exchanges', fields={'stationCallsign': 'BI1M601', 'call': X,
                'exchangeDate': '2026-11-01', 'exchangeTime': '11:12', 'location': '私有交换地点',
                'message': '私有留言'}, source='私有来源')
            eye = f.call('POST', f.path('eyeball-cards'), {'requestId': token(),
                'batchId': batch['batchId'], 'batchVersion': batch['version'],
                'designVersion': design['version'], 'exchangeId': exchange['id'],
                'exchangeVersion': exchange['version']}, (201,), 'create M602 online-eye snapshot')
            eye = action(f, f.remember('cards', eye), 'complete')
    return cards[0], cards[1], eye, sources, [f.get('cardbatches', b['batchId'], i) for i, b in enumerate(batches)]


def browser(f, row):
    from playwright.sync_api import sync_playwright, expect
    f.step = 'public 375px browser explicit confirmation and lost-response readback'
    errors, statuses = [], []
    path = '/apis/api.qsl.halo.run/v1alpha1/receipt#' + '/'.join(row['body'][k] for k in ('parcelId', 'groupId', 'token'))
    shots = ROOT / 'docs/delivery/evidence'
    with sync_playwright() as pw:
        browser = pw.chromium.launch(channel='msedge', headless=True)
        context = browser.new_context(viewport={'width': 375, 'height': 812})
        page = context.new_page()
        page.on('pageerror', lambda e: errors.append(str(e)))
        page.on('response', lambda response: statuses.append(response.status)
                if '/receipt/' in response.url else None)
        page.goto(BASE + path)
        expect(page.locator('#content')).to_be_visible()
        expect(page.locator('#result')).to_have_text('尚未确认收到')
        f.check(public(f, row['body'])['confirmedAt'] is None, 'opening the public page records no receipt')
        page.locator('#confirm').click()
        expect(page.locator('#confirmation-summary')).to_contain_text('共 2 张')
        page.locator('#cancel').click()
        f.check(public(f, row['body'])['confirmedAt'] is None, 'cancelling the whole-group dialog records no receipt')
        page.screenshot(path=str(shots / 'm6-02-public-before-confirm.png'), full_page=True)

        # Actual server commits, but this browser loses that response. Never repeat the write.
        def lose_response(route):
            response = route.fetch()
            f.check(response.status == 200, 'server accepted exactly one browser whole-group confirmation')
            route.abort('failed')
        page.route('**/receipt/confirm', lose_response, times=1)
        page.locator('#confirm').click()
        page.locator('#submit').click()
        expect(page.locator('#retry')).to_be_visible()
        expect(page.locator('#content')).to_be_hidden()
        page.locator('#retry').click()
        expect(page.locator('#result')).to_contain_text('已确认收到')
        expect(page.locator('#action')).to_be_hidden()
        row['confirmed'] = public(f, row['body'])
        f.check(row['confirmed']['confirmedAt'] is not None, 'unknown browser result is recovered by reading the original receipt')
        page.locator('#time-mode').select_option('local')
        page.reload()
        expect(page.locator('#time-mode')).to_have_value('local')
        expect(page.locator('#result')).to_contain_text('已确认收到')
        f.check(page.evaluate('document.documentElement.scrollWidth <= innerWidth'), '375px public page has no horizontal overflow')
        page.screenshot(path=str(shots / 'm6-02-public-confirmed.png'), full_page=True)
        f.check(not errors and all(s == 200 for s in statuses), 'public page has no script errors or unexpected API statuses')
        context.close()
        browser.close()
    f.save()


def smoke(f, version):
    f.step = 'fresh M602 fixture setup'
    deployed = f.call('GET', '/apis/plugin.halo.run/v1alpha1/plugins/qsl-management', admin=True)
    f.check(deployed['spec']['version'] == version and deployed['status']['phase'] == 'STARTED', 'expected ordinary package is started')
    f.saved['pluginVersion'] = version
    a, b, eye, sources, stocks = pool(f)
    g = grant(f, 'OPERATE')
    p = create_parcel(f, command([group(f, 0, X, [a[0], a[1], eye]),
        group(f, 0, Y, [a[3]]), group(f, 1, X, b)]), site=True)
    original_groups = deepcopy(p['groups'])
    ax, ay, bx = [unavailable_access(p, item['groupId']) for item in p['groups']]
    for access in (ax, ay, bx):
        public(f, access, statuses=(404,))
        public(f, access, True, (404,), acknowledgement='ALL_RECEIVED')
    f.call('GET', f.path('parcels', p['parcelId'], site=True) + '/receipt-link?' + urlencode({'groupId': ax['groupId']}),
           statuses=(409,), label='no backend capability before physical dispatch')

    f.step = 'single-card removal, empty group and same-recipient replacement'
    p = return_card(f, p, a[0], site=True)
    f.check(p['groups'][0]['cardIds'] == [a[1]['cardId'], eye['cardId']], 'removing one Card keeps the other same-group Cards')
    f.check(p['groups'][1:] == original_groups[1:], 'other instance and recipient groups remain byte-equivalent')
    p = return_card(f, p, a[3], site=True)
    f.check(not p['terminated'] and not p['groups'][1]['active'], 'empty group retained while physical parcel remains active')
    p = add(f, p, [group(f, 0, Y, [a[4]])], site=True)
    f.check(len(p['groups']) == 4 and p['groups'][0]['groupId'] == ax['groupId'], 'addition preserves nonempty group identity and retains empty history')
    new_ay = next(item for item in p['groups'] if item['recipientCallsign'] == Y and item['active'])
    f.check(new_ay['groupId'] != ay['groupId'], 'same-recipient replacement has a fresh group identity')
    p = dispatch(f, p, site=True)
    rows = [receipt(f, p, item, site=True) for item in p['groups'] if item['active']]
    ax = next(r['body'] for r in rows if r['body']['groupId'] == ax['groupId'])
    bx = next(r['body'] for r in rows if r['body']['groupId'] == bx['groupId'])
    for access in (ay, {**ax, 'groupId': bx['groupId']}, {**ax, 'token': '!' * 43},
                   {**ay, 'groupId': new_ay['groupId']}):
        public(f, access, statuses=(404,))
        public(f, access, True, (404,), acknowledgement='ALL_RECEIVED')
    for row in rows:
        initial = public(f, row['body'])
        f.check(initial['confirmedAt'] is None, 'dispatch and anonymous view cannot imply receipt')
        f.check(set(initial) == {'senderCallsign', 'recipientCallsign', 'cards', 'confirmedAt'}, 'public projection exposes only approved group summary fields')
        f.check(all(set(c) == {'cardId', 'qsos', 'type', 'exchangeDate', 'exchangeTime'} and
                    all(set(q) == {'qsoDate', 'mode', 'band'} for q in c['qsos']) for c in initial['cards']),
                'public summaries exclude contacts, private text, source IDs and other group data')
    ax_row = next(r for r in rows if r['body']['groupId'] == ax['groupId'])
    # Registered capability permits checking validation (400) through the bounded helper.
    public(f, ax_row['body'], True, (400,), acknowledgement=None)

    f.step = 'authorization revoked independently from blocked existing-card capabilities'
    grant(f, 'READ', g)
    f.call('GET', f.path('parcels', p['parcelId']) + '/receipt-link?' + urlencode({'groupId': ax['groupId']}),
           statuses=(403,), user=f.operator, label='read-only staff cannot obtain confirmation capability')
    governance = API + '/instance-governance/' + f.saved['scopes'][0]
    state = f.call('GET', governance, admin=True)
    f.call('PUT', governance + '/block', {'version': state['version'], 'blocked': True}, admin=True,
           label='block only fresh A instance after concrete Cards exist')
    for row in rows:
        public(f, row['body'])
    f.check(True, 'all existing A and B group capabilities remain readable after A blocking and grant downgrade')

    f.step = 'independent whole-group confirmation with no email'
    for row in rows:
        result = public(f, row['body'], True, acknowledgement='ALL_RECEIVED')
        row['confirmed'] = result
        f.check(public(f, row['body'], True, acknowledgement='ALL_RECEIVED') == result,
                'repeat confirmation keeps the first result and UTC time')
        current = f.get('parcels', p['parcelId'], site=True)
        expected = {r['body']['groupId'] for r in rows if 'confirmed' in r}
        f.check({item['groupId'] for item in current['groups'] if item['receipt']} == expected,
                'only explicitly confirmed groups change, even with identical sender text and final receiver')
    events = [e for e in f.audits(p['parcelId']) if e['action'] == 'CONFIRM_RECEIPT']
    f.check(len(events) == 3, 'three active groups produce exactly three confirmation events')
    f.save()
    finish_flow(f, a, sources, stocks)


def finish_flow(f, a, sources, stocks):
    f.step = 'empty parcel terminates and cannot be reused'
    c = action(f, f.get('cards', a[0]['cardId']), 'complete')
    empty = create_parcel(f, command([group(f, 0, X, [c])]))
    old = unavailable_access(empty, empty['groups'][0]['groupId'])
    empty = return_card(f, empty, c)
    f.check(empty['terminated'] and not empty['groups'][0]['active'], 'last-card return terminates parcel without deleting group history')
    f.call('POST', f.path('parcels', empty['parcelId']) + '/dispatch', {'version': empty['version'], 'method': 'POST'},
           statuses=(409,), label='empty terminated parcel cannot dispatch')
    add(f, empty, [group(f, 0, X, [a[2]])], statuses=(409,))
    public(f, old, statuses=(404,))
    public(f, old, True, (404,), acknowledgement='ALL_RECEIVED')
    finish_mobile(f, a[0], a[2], sources, stocks)


def finish_mobile(f, returned, unused, sources, stocks):
    f.step = 'new independent parcel cannot accept another parcels capability'
    c = f.get('cards', returned['cardId'])
    if c['stage'] != 'MADE':
        c = action(f, c, 'complete')
    unused = f.get('cards', unused['cardId'])
    mobile = dispatch(f, create_parcel(f, command([group(f, 0, X, [c, unused])])))
    ax = f.saved['publicReceipts'][0]['body']
    public(f, {**ax, 'parcelId': mobile['parcelId']}, statuses=(404,))
    mobile_row = receipt(f, mobile, mobile['groups'][0])
    browser(f, mobile_row)
    f.check(len([e for e in f.audits(mobile['parcelId']) if e['action'] == 'CONFIRM_RECEIPT']) == 1,
            'lost browser response and reload create no second confirmation event')
    f.step = 'independent source and stock preservation, then immutable readback baseline'
    governance = API + '/instance-governance/' + f.saved['scopes'][0]
    state = f.call('GET', governance, admin=True)
    f.call('PUT', governance + '/block', {'version': state['version'], 'blocked': False}, admin=True,
           label='restore only the dedicated fixture to its original unblocked state')
    for source in sources:
        f.compare(f.get('qsos', source['qsoId']), source, 'QSO facts and versions unchanged by confirmation or return')
    for i, stock in enumerate(stocks):
        f.compare(f.get('cardbatches', stock['batchId'], i), stock, 'group operations neither occupy nor release inventory')
    f.freeze()


def continue_confirmed(run, mobile=False):
    """Resume the known read-only 403 failure; verify persisted receipts first."""
    f = Fixture.__new__(Fixture)
    f.mode, f.run, f.read_base = 'smoke', run, BASE
    f.file = ROOT / '.dev' / f'm6-01-{run}-fixture.json'
    f.credentials_file = ROOT / '.dev' / f'm6-01-{run}-credentials.json'
    f.saved = f.read(f.file)
    assert not f.saved['complete'] and len(f.saved['publicReceipts']) == 3
    f.operator = f.read(f.credentials_file)['operator']
    f.owner = f.read(ROOT / '.dev/m2-03-fixture.json')['users']['owner']
    f.admin = f.read(STATE)['admin']
    f.checks, f.trace, f.step = [], [], 'verify previous confirmation results before continuing'
    reports = sorted((ROOT / '.dev').glob(f'm6-02-{run}-smoke-*.json'))
    previous = next(f.read(p) for p in reports if f.read(p)['trace'][-1]['status'] == 403
                    and '/audit?' in f.read(p)['trace'][-1]['path'])
    assert previous['trace'][-1]['status'] == 403 and '/audit?' in previous['trace'][-1]['path']
    if mobile:
        last = f.read(reports[-1])['trace'][-1]
        assert last['status'] == 409 and last['path'].endswith('/parcels')
    trace = previous['trace']
    for row in f.saved['publicReceipts']:
        result = public(f, row['body'])
        expected = next(t['response'] for t in reversed(trace) if t['path'] == PUBLIC + '/confirm'
                        and t['status'] == 200 and t['request']['groupId'] == row['body']['groupId'])
        f.compare(result, expected, 'resume preserves the exact already committed group receipt; no confirmation replay')
        row['confirmed'] = result
    parcel_id = f.saved['publicReceipts'][0]['body']['parcelId']
    events = [e for e in f.audits(parcel_id) if e['action'] == 'CONFIRM_RECEIPT']
    f.check(len(events) == 3, 'three original active groups still have exactly three confirmation events')
    cards = [t['response'] for t in trace if t['label'] == 'create dedicated M601 cards']
    sources = [t['response'] for t in trace if t['label'] == 'create dedicated M601 qsos']
    stocks = [t['response'] for t in trace if t['label'] == 'read complete M601 cardbatches']
    assert len(cards) == len(sources) == 6 and len(stocks) == 2
    f.save()
    try:
        if mobile:
            finish_mobile(f, cards[0], cards[2], sources, stocks)
        else:
            finish_flow(f, cards[:5], sources, stocks)
    except Exception as error:
        f.finish(False, error)
        raise SystemExit(1)
    f.finish(True)


def main():
    sys.stdout.reconfigure(encoding='utf-8')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=('smoke', 'readback', 'continue-confirmed', 'continue-mobile'))
    parser.add_argument('--run', required=True)
    parser.add_argument('--expected-version', default='3.0.0-m6.1.4')
    args = parser.parse_args()
    assert args.run.startswith('m602-'), 'dedicated run prefix required'
    if args.mode.startswith('continue-'):
        continue_confirmed(args.run, args.mode == 'continue-mobile')
        return
    f = Fixture(args.mode, args.run)
    try:
        if args.mode == 'smoke':
            smoke(f, args.expected_version)
        else:
            f.readback(args.expected_version)
    except Exception as error:
        f.finish(False, error)
        raise SystemExit(1)
    f.finish(True)


if __name__ == '__main__':
    main()
