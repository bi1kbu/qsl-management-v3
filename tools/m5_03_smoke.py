"""M5-03 isolated 8091 HTTP checks and immutable restart readback.

Creates dedicated instances and attachments only. Full responses and credentials
remain in ignored .dev. Public evidence contains assertion labels and statuses.
"""

import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import redirect_stdout
from datetime import datetime, timezone
import hashlib
import io
import json
import re
import sys
from urllib.parse import urlencode, urlsplit
from urllib.request import urlopen
import uuid

from m0_smoke import API, BASE, ROOT, STATE, STORE, request
from m1_02_smoke import png_fixture, upload_fixture


ATTACHMENTS = '/apis/storage.halo.run/v1alpha1/attachments/'
CHECKS, TRACE = [], []
SAVED = FIXTURE = MODE = None
STEP = 'initialize'


def write_json(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + '\n', encoding='utf-8', newline='\n')


def read(path):
    return json.loads(path.read_text(encoding='utf-8'))


def save():
    write_json(FIXTURE, SAVED)


def check(condition, label):
    CHECKS.append({'check': label, 'passed': bool(condition)})
    assert condition, label
    print('PASS:', label, flush=True)


def base():
    return API + '/instances/' + SAVED['instance']['callsignId']


def path(item=None):
    return base() + '/received-items' + ('/' + item if item else '')


def call(method, target, body=None, user=None, statuses=(200,), label='received HTTP', content_type='application/json'):
    if method != 'GET':
        assert MODE == 'smoke', 'readback is read-only'
        local = any(target.startswith(API + '/instances/' + iid + '/') for iid in SAVED['scopes'])
        attachment = target.startswith(ATTACHMENTS) and target[len(ATTACHMENTS):] in SAVED['attachments']
        create = method == 'POST' and target == API + '/instances' and body.get('callsign') == 'BI1M503'
        governance = any(target == API + '/instance-governance/' + iid + '/block' for iid in SAVED['scopes'])
        raw_denied = target.startswith(STORE + '/receiveditems') and statuses == (403,)
        assert local or attachment or create or governance or raw_denied, 'write outside fixture refused'
    payload = json.dumps(body, ensure_ascii=False) if content_type == 'application/json-patch+json' else body
    status, response = request(method, target, payload, user=user, content_type=content_type)
    TRACE.append({'method': method, 'path': target, 'status': status, 'response': response, 'label': label})
    CHECKS.append({'check': label, 'status': status, 'passed': status in statuses})
    assert status in statuses, label + ': unexpected HTTP status'
    return response


def fields(**changes):
    return {'kind': 'QSL', 'call': ' bg4m503/p ', 'receivedDate': '2026-10-26',
            'name': None, 'note': '独立收到实物备注 M503', **changes}


def create(owner, value=None, images=None, command=None):
    command = command or {'requestId': str(uuid.uuid4()), 'fields': value or fields(), 'images': images or []}
    item = call('POST', path(), command, owner, (201,), 'create or replay physical receipt')
    SAVED['ids'][item['id']] = command
    save()
    return item


def get(owner, item):
    return call('GET', path(item), user=owner, label='read physical receipt')


def edit(owner, item, **changes):
    return call('PUT', path(item['id']), {'version': item['version'], 'fields': item['fields'],
        'images': [{key: image['reference'][key] for key in ('attachmentName', 'side', 'purpose')}
                   for image in item['images']], **changes}, owner, label='correct physical receipt')


def grant(owner, operator, current=None, level='OPERATE'):
    if current is None:
        return call('POST', base() + '/grants', {'requestId': str(uuid.uuid4()), 'username': operator['name'],
            'p01': 'READ', 'p02': 'READ', 'p03': level}, owner, (201,), 'grant fixture P03')
    return call('PUT', base() + '/grants/' + current['grantId'], {
        **{key: current[key] for key in ('version', 'active', 'p01', 'p02')}, 'p03': level},
        owner, label='change fixture P03 grant')


def upload(owner, color):
    content = png_fixture(*color)
    with redirect_stdout(io.StringIO()):
        attachment = upload_fixture(owner, content, 'image/png', 'png')
    name = attachment['metadata']['name']
    SAVED['attachments'][name] = {'path': urlsplit(attachment['status']['permalink']).path,
                                  'hash': hashlib.sha256(content).hexdigest()}
    save()
    return attachment


def audits(owner, item_id):
    events = []
    for date in sorted(set(SAVED['auditDates'] + [datetime.now(timezone.utc).date().isoformat()])):
        page = 1
        while True:
            value = call('GET', base() + '/audit?' + urlencode({'from': date, 'to': date,
                'resource': 'ReceivedItem', 'objectId': item_id, 'page': page, 'size': 100}), user=owner)
            events.extend(value['items'])
            if page * 100 >= value['total']:
                break
            page += 1
    check(all(row['objectId'] == item_id and row['resource'] == 'ReceivedItem' for row in events),
          'audit filter returns only this physical item')
    return [row for row in events if row['action'] != 'READ_CONTENT']


def freeze(owner):
    return {target: call('GET', target, user=owner, label='freeze business response') for target in SAVED['targets']}


def smoke(owner, operator, admin):
    global STEP
    STEP = 'dedicated instances and authorization'
    for _ in range(2):
        instance = call('POST', API + '/instances', {'requestId': str(uuid.uuid4()), 'callsign': 'BI1M503'},
                        owner, (201,), 'create isolated receipt instance')
        SAVED['scopes'].append(instance['callsignId'])
        if 'instance' not in SAVED:
            SAVED['instance'] = instance
        save()
    call('GET', path(), user=operator, statuses=(403,), label='unshared receipt access denied')
    shared = grant(owner, operator)
    STEP = 'strict fields, real number allocation and retry'
    for invalid in (fields(call=''), fields(kind='EYEBALL', call=None), fields(kind=0), fields(kind='0'),
                    fields(receivedDate=None), fields(receivedDate='2026-02-30'), fields(name='not OTHER')):
        call('POST', path(), {'requestId': str(uuid.uuid4()), 'fields': invalid}, owner, (400,),
             'invalid date, type or card callsign rejected')
    first = create(operator)
    check(first['number'] == 'R-000001' and first['fields']['call'] == 'BG4M503/P'
          and 'receivedTime' not in first['fields'], 'date-only receipt and first instance number')
    original = SAVED['ids'][first['id']]
    again = create(operator, command=original)
    check(again == first, 'same creation request returns identical original')
    first = edit(owner, first, fields=fields(call='BG4M503/P', note='更正后记录'))
    check(create(operator, command=original) == first, 'old creation retry returns current edited content')
    call('PUT', path(first['id']), {'version': again['version'], 'fields': fields()}, owner, (409,),
         'stale edit cannot replace later correction')
    call('POST', path(), {**original, 'fields': fields(note='wrong retry')}, operator, (409,),
         'request identifier cannot be reused for different facts')
    eye = create(owner, fields(kind='EYEBALL', call='BG4EYE', receivedDate='2026-10-25'))
    other = create(owner, fields(kind='OTHER', call=None, name='纪念章', receivedDate='2025-01-01'))
    commands = [{'requestId': str(uuid.uuid4()), 'fields': fields(kind='OTHER', call=None, name='并发实物')} for _ in range(10)]
    with ThreadPoolExecutor(max_workers=4) as pool:
        values = list(pool.map(lambda command: call('POST', path(), command, owner, (201,), 'concurrent physical receipt'), commands))
    check(sorted(value['sequence'] for value in values) == list(range(4, 14)), 'concurrent numbering crosses numeric 9/10 without repeats')
    for value, command in zip(values, commands):
        SAVED['ids'][value['id']] = command
    other_scope = API + '/instances/' + SAVED['scopes'][1] + '/received-items'
    second = call('POST', other_scope, {'requestId': str(uuid.uuid4()), 'fields': fields()}, owner, (201,))
    check(second['number'] == 'R-000001', 'different instance has its own sequence')
    SAVED['targets'].append(other_scope + '/' + second['id'])
    call('GET', other_scope + '/' + first['id'], user=owner, statuses=(404,), label='physical item cannot cross instance')
    for method, target in (('POST', STORE + '/receiveditems'), ('PUT', STORE + '/receiveditems/' + first['id'])):
        call(method, target, {}, owner, (403,), 'raw extension cannot bypass received invariants')
    STEP = 'combined query and content boundaries'
    query = {'kind': 'QSL', 'number': first['number'], 'call': ' bg4m503/p ', 'from': '2026-10-26', 'to': '2026-10-26'}
    result = call('GET', path() + '?' + urlencode(query), user=operator)
    check(result['total'] == 1 and result['items'][0]['id'] == first['id'], 'all receipt query conditions compose exactly')
    check(not {'note', 'images', 'imageHistory', 'fields'} & result['items'][0].keys(), 'summary excludes full notes and file references')
    check(call('GET', path() + '?to=2025-12-31', user=owner)['total'] == 1, 'single-sided date query includes old object')
    for query in ('from=2026-10-27&to=2026-10-26', 'kind=bad', 'deleted=1', 'number=R-000000', 'page=0', 'size=101'):
        call('GET', path() + '?' + query, user=owner, statuses=(400,), label='invalid list query rejected')
    STEP = 'images, collaborator corrections and immutable historical references'
    a, b, foreign = upload(owner, (31, 82, 161)), upload(owner, (161, 64, 31)), upload(operator, (45, 155, 85))
    ia, ib, other_image = [item['metadata']['name'] for item in (a, b, foreign)]
    photos = [{'attachmentName': ia, 'side': 'FRONT', 'purpose': '正面扫描'},
              {'attachmentName': ib, 'side': 'BACK', 'purpose': None}]
    pictured = create(owner, fields(kind='EYEBALL', call='BG4PHOTO'), photos)
    name_at_selection = pictured['images'][0]['reference']['fileName']
    check(name_at_selection == a['spec']['displayName'], 'saved filename is Halo name at selection')
    call('POST', path(), {'requestId': str(uuid.uuid4()), 'fields': fields(), 'images': [
        {'attachmentName': other_image, 'side': 'FRONT'}]}, owner, (400,), 'cannot newly select someone else attachment')
    for images in ([photos[0], photos[0]], [{'attachmentName': ia, 'side': 0}]):
        call('POST', path(), {'requestId': str(uuid.uuid4()), 'fields': fields(), 'images': images}, owner, (400,),
             'duplicate image and enum ordinal rejected')
    current_attachment = call('GET', ATTACHMENTS + ia, user=admin)
    current_attachment['spec']['displayName'] = 'renamed-after-selection.png'
    call('PUT', ATTACHMENTS + ia, current_attachment, admin, label='native ordinary image metadata remains editable')
    pictured = edit(operator, pictured, images=[{**photos[1], 'purpose': '保留背面'}])
    check(pictured['images'][0]['reference']['attachmentName'] == ib
          and any(image['reference']['fileName'] == name_at_selection for image in pictured['imageHistory']),
          'collaborator retains other uploader image and removed original filename history')
    check({image['reference']['attachmentName'] for image in pictured['imageHistory']} == {ia, ib},
          'removed and repurposed images both retain original reference')
    for image in (ia, ib):
        call('DELETE', ATTACHMENTS + image, user=admin, statuses=(403,), label='superuser cannot delete ever-referenced file')
        current_attachment = call('GET', ATTACHMENTS + image, user=admin)
        current_attachment['status']['permalink'] = '/upload/m503-wrong.png'
        call('PUT', ATTACHMENTS + image, current_attachment, admin, (403,), 'file address replacement forbidden')
        call('PATCH', ATTACHMENTS + image, [{'op': 'replace', 'path': '/status/permalink', 'value': '/upload/wrong.png'}],
             admin, (403,), 'JSON Patch file replacement forbidden', 'application/json-patch+json')
    STEP = 'soft delete and P03 boundaries'
    call('POST', path(pictured['id']) + '/soft-delete', {'version': pictured['version']}, operator, (403,),
         'P03 operation cannot soft delete')
    deleted = call('POST', path(pictured['id']) + '/soft-delete', {'version': pictured['version']}, owner)
    check(deleted['softDeleted'], 'manager soft deletes without releasing or unlinking images')
    for suffix in ('', '/status'):
        call('GET', path(pictured['id']) + suffix, user=operator, statuses=(403,), label='operator cannot inspect hidden item')
    call('GET', path() + '?deleted=true', user=operator, statuses=(403,), label='operator hidden list denied')
    hidden = get(owner, pictured['id'])
    check(hidden['images'] == pictured['images'] and hidden['imageHistory'] == pictured['imageHistory'],
          'soft deletion preserves all current and historic attachments')
    call('PUT', path(hidden['id']), {'version': hidden['version'], 'fields': fields()}, owner, (409,),
         'soft-deleted physical receipt cannot be edited')
    call('DELETE', ATTACHMENTS + ia, user=admin, statuses=(403,), label='soft deletion never releases file protection')
    after_delete = create(owner, fields(kind='OTHER', call=None))
    check(after_delete['sequence'] == pictured['sequence'] + 1, 'soft-deleted highest number is not reused')
    shared = grant(owner, operator, shared, 'READ')
    get(operator, first['id'])
    call('POST', path(), {'requestId': str(uuid.uuid4()), 'fields': fields()}, operator, (403,), 'read-only cannot register')
    shared = grant(owner, operator, shared, 'MANAGE')
    check(get(operator, pictured['id'])['softDeleted'], 'shared P03 manager can inspect hidden receipt')
    STEP = 'blocked instance reads, writes and recovery'
    gov = API + '/instance-governance/' + SAVED['instance']['callsignId']
    current = call('GET', gov, user=admin)
    call('PUT', gov + '/block', {'version': current['version'], 'blocked': True}, admin)
    call('GET', path(), user=owner, statuses=(403,), label='blocked instance denies ordinary receipt access')
    get(admin, pictured['id'])
    call('GET', path() + '?deleted=true', user=admin, label='blocked superuser may inspect hidden receipts')
    call('POST', path(pictured['id']) + '/retry-audit', user=admin, label='blocked superuser can recover receipt audit')
    call('POST', path(), {'requestId': str(uuid.uuid4()), 'fields': fields()}, admin, (403,),
         'blocked superuser cannot continue receipt business writes')
    current = call('GET', gov, user=admin)
    call('PUT', gov + '/block', {'version': current['version'], 'blocked': False}, admin)
    STEP = 'independent business and final immutable snapshot'
    for resource in ('qsos', 'cards', 'parcels', 'eyeball-exchanges', 'cardbatches'):
        check(call('GET', base() + '/' + resource, user=owner)['total'] == 0,
              'receiving creates no ' + resource + ' or inventory use')
    check(call('GET', base() + '/activities', user=owner)['total'] == 1, 'receiving creates no additional activity')
    SAVED['targets'].extend(path(item) for item in SAVED['ids'])
    SAVED['targets'].extend([path() + '?size=100', path() + '?deleted=true', base()])
    SAVED['snapshot'] = freeze(owner)
    SAVED['audits'] = {item: audits(owner, item) for item in SAVED['ids']}
    check(all(events for events in SAVED['audits'].values()), 'every receipt retains business audit')
    SAVED['complete'] = True
    save()


def readback(owner):
    for target, value in freeze(owner).items():
        check(value == SAVED['snapshot'][target], 'all received facts, versions, numbers and refs survive restart')
    for item, previous in SAVED['audits'].items():
        current = {row['id']: row for row in audits(owner, item)}
        check(all(current.get(row['id']) == row for row in previous), 'original received audit identities and contents retained')
    for reference in SAVED['attachments'].values():
        assert reference['path'].startswith('/upload/')
        with urlopen(BASE + reference['path'], timeout=30) as response:
            actual = hashlib.sha256(response.read()).hexdigest()
        check(actual == reference['hash'], 'stored image bytes retained after actual restart')


def main():
    global SAVED, FIXTURE, MODE
    sys.stdout.reconfigure(encoding='utf-8')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=('smoke', 'readback'))
    parser.add_argument('--run', required=True)
    args = parser.parse_args()
    assert re.fullmatch('[a-z0-9-]+', args.run), 'invalid run tag'
    MODE = args.mode
    FIXTURE = ROOT / '.dev' / f'm5-03-{args.run}-fixture.json'
    passed = False
    try:
        state, source = read(STATE), read(ROOT / '.dev/m2-03-fixture.json')
        assert state['base'] == source['base'] == BASE == 'http://127.0.0.1:8091'
        owner, operator = source['users']['owner'], source['users']['operator']
        if MODE == 'smoke':
            assert not FIXTURE.exists(), 'cannot reuse a previous fixture'
            SAVED = {'base': BASE, 'complete': False, 'ids': {}, 'scopes': [], 'attachments': {}, 'targets': [],
                     'auditDates': [datetime.now(timezone.utc).date().isoformat()]}
            save()
            with redirect_stdout(io.StringIO()):
                # Warm native sessions before concurrent requests; no credentials in console output.
                for user in (owner, operator, state['admin']):
                    request('GET', API + '/instances', user=user)
            smoke(owner, operator, state['admin'])
        else:
            SAVED = read(FIXTURE)
            assert SAVED['base'] == BASE and SAVED['complete']
            readback(owner)
        passed = all(row['passed'] for row in CHECKS)
    except Exception as error:
        CHECKS.append({'check': 'failure during ' + STEP, 'passed': False, 'errorType': type(error).__name__})
        if SAVED is not None and MODE == 'smoke':
            SAVED['failure'] = {'step': STEP, 'type': type(error).__name__, 'message': str(error)}
            save()
        print('FAIL:', STEP, type(error).__name__, flush=True)
    finally:
        stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
        write_json(ROOT / '.dev' / f'm5-03-{args.run}-{MODE}-{stamp}.json', {'passed': passed, 'trace': TRACE})
        output = ROOT / 'docs/delivery/evidence' / f'm5-03-http-{MODE}-{args.run}.json'
        if output.exists():
            output = output.with_name(output.stem + '-' + stamp + '.json')
        write_json(output, {'mode': MODE, 'passed': passed, 'checkCount': len(CHECKS),
                           'passedCheckCount': sum(row['passed'] for row in CHECKS), 'checks': CHECKS})
    raise SystemExit(0 if passed else 1)


if __name__ == '__main__':
    main()
