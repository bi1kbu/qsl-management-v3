"""Read the original M5-03 objects plus its one recorded post-freeze number check.

Usage: python tools/m5_04_legacy_received_readback.py --expected-version 3.0.0-m5.4.1
No business mutations or changes to old fixture files are permitted. The sole
allowed list addition is the exact object recorded by the explicit number
fixture; all original fields, business audits, list ordering and image bytes
must remain unchanged. Full responses remain in ignored .dev.
"""

import argparse
from contextlib import redirect_stdout
from copy import deepcopy
from datetime import datetime, timezone
import hashlib
import io
import json
import sys
from urllib.parse import parse_qs, urlencode, urlsplit
from urllib.request import urlopen

from m0_smoke import API, BASE, ROOT, STATE, request
from m5_03_smoke import write_json


FIXTURE = ROOT / '.dev/m5-03-verified2-fixture.json'
NUMBER = ROOT / '.dev/m5-03-restart-number-20261026T163805720483Z.json'
CHECKS, TRACE = [], []
DETAILS = {}


def read(path):
    return json.loads(path.read_text(encoding='utf-8'))


def check(condition, label):
    CHECKS.append({'check': label, 'passed': bool(condition)})
    assert condition, label
    print('PASS:', label, flush=True)


def compare(actual, expected, label):
    same = json.dumps(actual, sort_keys=True, ensure_ascii=False) == json.dumps(expected, sort_keys=True, ensure_ascii=False)
    if not same:
        DETAILS.setdefault('differences', []).append({'label': label, 'expected': expected, 'actual': actual})
    check(same, label)


def get(target, user, label):
    assert target.startswith('/') and not target.startswith('//'), 'only local GET paths permitted'
    with redirect_stdout(io.StringIO()):
        status, value = request('GET', target, user=user)
    TRACE.append({'method': 'GET', 'path': target, 'status': status, 'response': value, 'label': label})
    check(status == 200, label + ' returns HTTP 200')
    return value


def audits(base, object_id, owner, first_day):
    events = []
    page = 1
    while True:
        value = get(base + '/audit?' + urlencode({'from': first_day, 'to': datetime.now(timezone.utc).date().isoformat(),
                    'resource': 'ReceivedItem', 'objectId': object_id, 'page': page, 'size': 100}),
                    owner, 'read complete original received-item audit range')
        events.extend(value['items'])
        if page * 100 >= value['total']:
            break
        page += 1
    check(all(row['resource'] == 'ReceivedItem' and row['objectId'] == object_id for row in events),
          'audit filter includes only the selected original physical receipt')
    check(len(events) == len({row['id'] for row in events}), 'received audit event identities remain unique')
    return [row for row in events if row['action'] != 'READ_CONTENT']


def summary(value):
    result = {key: value[key] for key in ('id', 'callsignId', 'version', 'sequence', 'number', 'createdBy',
              'createdAt', 'updatedBy', 'updatedAt', 'softDeleted', 'auditPending')}
    result.update({key: value['fields'][key] for key in ('kind', 'call', 'receivedDate', 'name')})
    result['imageCount'] = len(value['images'])
    return result


def verify(expected_version):
    original_bytes, number_bytes = FIXTURE.read_bytes(), NUMBER.read_bytes()
    fixture, number, state = read(FIXTURE), read(NUMBER), read(STATE)
    credentials = read(ROOT / '.dev/m2-03-fixture.json')
    check(fixture['base'] == state['base'] == credentials['base'] == BASE == 'http://127.0.0.1:8091'
          and fixture['complete'] and number['complete'], 'complete original M5-03 and explicit number fixtures are available on 8091')
    owner, admin = credentials['users']['owner'], state['admin']
    base = API + '/instances/' + fixture['instance']['callsignId']
    collection = base + '/received-items'
    check(number['target'] == collection, 'recorded post-freeze number check belongs to the original instance')
    plugin = get('/apis/plugin.halo.run/v1alpha1/plugins/qsl-management', admin, 'read ordinary plugin version')
    check(plugin['spec']['version'] == expected_version and plugin['status']['phase'] == 'STARTED',
          'requested ordinary package is started for legacy received readback')
    new = number['result']
    check(new['id'] not in fixture['ids'] and not new['softDeleted'] and not new['auditPending']
          and new['fields']['kind'] == 'OTHER' and not new['images'] and not new['imageHistory'],
          'the sole expected addition is the completed active OTHER numbering object')
    compare(new['fields'], number['command']['fields'], 'recorded number-check fields match its original explicit command')
    compare(get(collection + '/' + new['id'], owner, 'read the recorded post-freeze number object'), new,
            'post-freeze number-check object retains every saved field, identity, timestamp and version')
    frozen_sequences = [value['sequence'] for target, value in fixture['snapshot'].items()
                        if urlsplit(target).path.startswith(collection + '/') and 'sequence' in value]
    check(new['sequence'] == max(frozen_sequences) + 1 and new['number'] == f"R-{new['sequence']:06d}",
          'the recorded later number follows the frozen maximum without reusing a soft-deleted number')

    list_count = 0
    protected = set()
    for index, (target, before) in enumerate(fixture['snapshot'].items(), 1):
        check(any(urlsplit(target).path == API + '/instances/' + scope
                  or urlsplit(target).path.startswith(API + '/instances/' + scope + '/') for scope in fixture['scopes']),
              'frozen received target remains inside its original isolated instances')
        actual = get(target, owner, 'read original frozen M5-03 response')
        expected = deepcopy(before)
        if urlsplit(target).path == collection:
            query = parse_qs(urlsplit(target).query)
            check(query in ({'size': ['100']}, {'deleted': ['true']}), 'every frozen list has an explicitly understood query')
            check(before['total'] == len(before['items']), 'the original dedicated list contains every matching frozen receipt')
            if query == {'size': ['100']}:
                expected['items'].append(summary(new))
                expected['items'].sort(key=lambda row: row['sequence'], reverse=True)
                expected['total'] += 1
            compare(actual, expected, 'original list changes only by the exact recorded post-freeze numbering object')
            list_count += 1
        else:
            compare(actual, expected, 'original frozen response ' + str(index) + ' retains all fields and JSON types')
            for image in before.get('images', []) + before.get('imageHistory', []):
                protected.add(image['reference']['attachmentName'])
    check(list_count == 2, 'both original active and soft-deleted lists were checked without ignoring extra rows')
    check(protected and protected.issubset(fixture['attachments']), 'all protected current and historical image references have original byte baselines')

    first_day = min(fixture['auditDates'] + [new['createdAt'][:10]])
    for object_id, before in fixture['audits'].items():
        current = audits(base, object_id, owner, first_day)
        compare({row['id']: row for row in current}, {row['id']: row for row in before},
                'all original received business audit events retain exact content with no unexpected business actions')
    new_audit = audits(base, new['id'], owner, first_day)
    expected_changes = [
        {'field': 'sequence', 'before': None, 'after': str(new['sequence'])},
        {'field': 'fields.kind', 'before': None, 'after': 'OTHER'},
        {'field': 'fields.receivedDate', 'before': None, 'after': new['fields']['receivedDate']},
        {'field': 'fields.name', 'before': None, 'after': new['fields']['name']},
        {'field': 'images', 'before': None, 'after': '[]'},
        {'field': 'imageHistory', 'before': None, 'after': '[]'},
        {'field': 'softDeleted', 'before': None, 'after': 'false'},
    ]
    compare(new_audit, [{'id': new['id'] + ':create', 'occurredAt': new['createdAt'], 'actor': new['createdBy'],
                         'callsignId': new['callsignId'], 'resource': 'ReceivedItem', 'objectId': new['id'],
                         'action': 'CREATE', 'changes': expected_changes}],
            'later numbering object retains its single original creation audit and explicit fields')

    for attachment_name, before in fixture['attachments'].items():
        attachment = get('/apis/storage.halo.run/v1alpha1/attachments/' + attachment_name, admin,
                         'read original attachment metadata including historical protected files')
        check(urlsplit(attachment['status']['permalink']).path == before['path'], 'native attachment keeps its original stored file path')
        assert before['path'].startswith('/upload/') and not before['path'].startswith('//')
        with urlopen(BASE + before['path'], timeout=30) as response:
            digest = hashlib.sha256(response.read()).hexdigest()
        check(digest == before['hash'], 'original received attachment retains its exact complete bytes')
    check(FIXTURE.read_bytes() == original_bytes and NUMBER.read_bytes() == number_bytes,
          'original frozen and numbering fixture bytes remain unchanged')


def main():
    sys.stdout.reconfigure(encoding='utf-8')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--expected-version', default='3.0.0-m5.4.1')
    args = parser.parse_args()
    passed = False
    try:
        verify(args.expected_version)
        passed = bool(CHECKS) and all(row['passed'] for row in CHECKS)
    except Exception as error:
        CHECKS.append({'check': 'legacy received readback completed', 'passed': False, 'errorType': type(error).__name__})
        DETAILS['failure'] = {'type': type(error).__name__, 'message': str(error)}
        print('FAIL: legacy received readback; details saved privately', flush=True)
    finally:
        stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
        write_json(ROOT / '.dev' / f'm5-04-legacy-received-readback-{stamp}.json',
                   {'passed': passed, 'trace': TRACE, **DETAILS})
        write_json(ROOT / 'docs/delivery/evidence' / f'm5-04-legacy-received-readback-{stamp}.json',
                   {'passed': passed, 'checkCount': len(CHECKS),
                    'passedCheckCount': sum(row['passed'] for row in CHECKS), 'checks': CHECKS})
    raise SystemExit(0 if passed else 1)


if __name__ == '__main__':
    main()
