"""Read frozen M5 facts after M6-01, validating only the explicit DTO additions.

Usage: python tools/m6_01_legacy_readback.py --expected-version <ordinary-version>
Original fixture bytes never change. Only GET and the original anonymous
receipt/view POST are allowed. Added Parcel/group capabilities and old-instance
continuation permissions are checked against exact expected values before
removal for comparison; every original field and JSON type must still match.
"""

import argparse
from contextlib import redirect_stdout
from copy import deepcopy
from datetime import datetime, timezone
import hashlib
import io
import json
import sys
from urllib.parse import urlencode, urlsplit
from urllib.request import urlopen

from m0_smoke import API, BASE, ROOT, STATE, request
from m5_03_smoke import write_json
from m5_05_smoke import READ_ACTIONS, PUBLIC


FIXTURES = ('m5-02-verified2', 'm5-04-verified4', 'm5-04-reply-delivery-verified2', 'm5-05-verified2')
LEGACY_READ_ACTIONS = READ_ACTIONS | {'READ_NOTE'}
CHECKS, TRACE, DETAILS = [], [], {}


def read(path):
    return json.loads(path.read_text(encoding='utf-8'))


def check(value, label):
    CHECKS.append({'check': label, 'passed': bool(value)})
    assert value, label
    print('PASS:', label, flush=True)


def same(a, b):
    return json.dumps(a, sort_keys=True, ensure_ascii=False) == json.dumps(b, sort_keys=True, ensure_ascii=False)


def additions(actual, frozen, expected, label):
    for key, value in expected.items():
        check(key not in frozen and key in actual and same(actual[key], value), label + ' validates exact added ' + key)
        del actual[key]


def normalize(actual, frozen):
    if isinstance(frozen, list):
        check(isinstance(actual, list) and len(actual) == len(frozen), 'legacy list count and ordering remain comparable')
        return [normalize(current, before) for current, before in zip(actual, frozen)]
    if not isinstance(frozen, dict) or not isinstance(actual, dict):
        return actual
    result = deepcopy(actual)
    if 'permissions' in frozen and isinstance(frozen['permissions'], dict) and 'p03Operate' in frozen['permissions']:
        additions(result['permissions'], frozen['permissions'], {
            'canContinueCards': frozen['permissions']['p03Operate'],
            'canManageExistingCards': frozen['permissions']['p03Manage']}, 'old unblocked instance')
    if 'parcelId' in frozen and 'groups' in frozen:
        check(frozen['route'] == result['route'] == 'DIRECT', 'old single-instance package still reads as DIRECT without route rewrite')
        task = frozen.get('returnTask')
        additions(result, frozen, {'bureauId': None, 'bureauName': None, 'bureauVersion': None,
            'partial': False, 'canManage': True, 'canRetryAudit': True,
            'returnPending': bool(task and not task['completed'])}, 'old single-instance parcel')
        check(len(result['groups']) == len(frozen['groups']), 'old parcel keeps every original confirmation group identity')
        for current, before in zip(result['groups'], frozen['groups']):
            additions(current, before, {'email': frozen.get('email'), 'active': bool(before['cardIds'])}, 'old direct group')
    # Recurse only through properties present in the original response. Unrecognized
    # added fields remain in result and make the final exact comparison fail.
    for key, before in frozen.items():
        if key in result:
            result[key] = normalize(result[key], before)
    return result


def compare(actual, expected, label):
    normalized = normalize(actual, expected)
    if not same(normalized, expected):
        DETAILS.setdefault('differences', []).append({'label': label, 'expected': expected, 'actual': actual})
    check(same(normalized, expected), label + ' preserves every original field and JSON type')


def call(target, owner, body=None, public=False):
    assert target.startswith('/') and not target.startswith('//')
    assert not public or target == PUBLIC + '/view'
    method = 'POST' if public else 'GET'
    with redirect_stdout(io.StringIO()):
        status, value = request(method, target, body, user=None if public else owner)
    TRACE.append({'method': method, 'path': target, 'request': body, 'status': status, 'response': value})
    check(status == 200, 'original controlled or anonymous read returns HTTP 200')
    return value


def audits(fixture, object_id, owner):
    targets = [path for path in fixture['snapshot'] if urlsplit(path).path.endswith('/' + object_id) and '/instances/' in path]
    check(bool(targets), 'original audit object has an exact frozen instance-scoped detail target')
    scopes = {path.split('/instances/', 1)[1].split('/', 1)[0] for path in targets}
    check(len(scopes) == 1, 'legacy object still belongs to one exact original instance')
    scope = next(iter(scopes))
    page, rows = 1, []
    while True:
        value = call(API + '/instances/' + scope + '/audit?' + urlencode({'from': min(fixture['auditDates']),
            'to': datetime.now(timezone.utc).date().isoformat(), 'objectId': object_id, 'page': page, 'size': 100}), owner)
        check(all(row['callsignId'] == scope and row['objectId'] == object_id for row in value['items']),
              'legacy audit page contains only the original requested instance and object')
        rows.extend(value['items'])
        if page * 100 >= value['total']:
            break
        page += 1
    check(len(rows) == len({row['id'] for row in rows}), 'original audit identities remain unique')
    return {row['id']: row for row in rows}


def verify(expected_version):
    state, credentials = read(STATE), read(ROOT / '.dev/m2-03-fixture.json')
    check(state['base'] == credentials['base'] == BASE == 'http://127.0.0.1:8091', 'legacy comparison remains on isolated source 8091')
    owner = credentials['users']['owner']
    plugin = call('/apis/plugin.halo.run/v1alpha1/plugins/qsl-management', state['admin'])
    check(plugin['spec']['version'] == expected_version and plugin['status']['phase'] == 'STARTED',
          'the explicitly requested M601 ordinary package is started')
    for name in FIXTURES:
        source = ROOT / '.dev' / (name + '-fixture.json')
        original_bytes = source.read_bytes()
        fixture = read(source)
        check(fixture['base'] == BASE and fixture['complete'], 'the selected original M5 fixture is complete and unchanged in provenance')
        for index, (target, before) in enumerate(fixture['snapshot'].items(), 1):
            compare(call(target, owner), before, name + ' frozen response ' + str(index))
        for object_id, before in fixture['audits'].items():
            current = audits(fixture, object_id, owner)
            original = {row['id']: row for row in before}
            check(all(key in current and same(current[key], row) for key, row in original.items()),
                  'all originally frozen audit events preserve their exact identity, actor, UTC time and content')
            check(all(row['action'] in LEGACY_READ_ACTIONS and row['changes'] == []
                      for key, row in current.items() if key not in original),
                  'only known empty-change read audits may be added to the original objects')
        receipts = fixture.get('publicReceipts', [])
        if 'publicBody' in fixture:
            receipts = receipts + [{'body': fixture['publicBody'], 'confirmed': fixture['publicConfirmed']}]
        for row in receipts:
            actual = call(PUBLIC + '/view', owner, row['body'], public=True)
            check(same(actual, row['confirmed']), 'old public tokens, Card set and confirmation UTC time remain exactly unchanged')
        for image in fixture.get('attachments', {}).values():
            check(image['path'].startswith('/upload/') and not image['path'].startswith('//'), 'original attachment path stays on native local storage')
            with urlopen(BASE + image['path'], timeout=30) as response:
                digest = hashlib.sha256(response.read()).hexdigest()
            check(digest == image['hash'], 'original attachment bytes remain identical')
        check(source.read_bytes() == original_bytes, 'the original M5 frozen fixture bytes were never edited')


def main():
    sys.stdout.reconfigure(encoding='utf-8')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--expected-version', required=True)
    args = parser.parse_args()
    passed = False
    try:
        verify(args.expected_version)
        passed = bool(CHECKS) and all(row['passed'] for row in CHECKS)
    except Exception as error:
        CHECKS.append({'check': 'legacy M5 comparison completed', 'passed': False, 'errorType': type(error).__name__})
        DETAILS['failure'] = {'type': type(error).__name__, 'message': str(error)}
        print('FAIL: legacy comparison; full details remain private', flush=True)
    finally:
        stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
        write_json(ROOT / '.dev' / f'm6-01-legacy-readback-{stamp}.json', {'passed': passed, 'trace': TRACE, **DETAILS})
        write_json(ROOT / 'docs/delivery/evidence' / f'm6-01-legacy-readback-{stamp}.json', {'passed': passed,
                   'checkCount': len(CHECKS), 'passedCheckCount': sum(row['passed'] for row in CHECKS), 'checks': CHECKS})
    raise SystemExit(0 if passed else 1)


if __name__ == '__main__':
    main()
