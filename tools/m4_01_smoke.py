"""M4-01 isolated HTTP smoke on Halo 8091; never deploys or changes grants.

Run ``smoke`` once (``smoke --resume`` after a partial failure). Run ``readback``
only after the ordinary package has actually restarted. All writes stay in the
new BI1M401 instance or its own uploaded attachments. Earlier fixtures are read
only. The private fixture holds synthetic business snapshots; public reports
contain only check labels and statuses.
"""

import argparse
from datetime import datetime, timezone
import json
import re
import sys
import uuid
from urllib.parse import urlsplit
import urllib.request

from m0_smoke import API, BASE, ROOT, STATE, request
from m1_01_smoke import write_json
from m1_02_smoke import png_fixture, upload_fixture


FIXTURE = ROOT / '.dev/m4-01-fixture.json'
CHECKS = []
STEP = 'initialization'
SAVED = None
STORAGE = '/apis/storage.halo.run/v1alpha1/attachments/'


def read(path):
    return json.loads(path.read_text(encoding='utf-8'))


def save():
    write_json(FIXTURE, SAVED)


def check(condition, label):
    CHECKS.append({'check': label, 'passed': bool(condition)})
    if not condition:
        raise AssertionError(label)
    print('PASS:', label, flush=True)


def base():
    return API + '/instances/' + SAVED['instance']['callsignId']


def path(kind, name=None):
    value = base() + '/' + kind
    return value if name is None else value + '/' + name


def call(method, target, body=None, user=None, statuses=(200,), label='M4-01 HTTP',
         content_type='application/json'):
    if method != 'GET':
        own = SAVED.get('instance', {}).get('callsignId') if SAVED else None
        creating_instance = (method == 'POST' and target == API + '/instances'
                             and isinstance(body, dict) and body.get('callsign') == 'BI1M401')
        own_business = own is not None and target.startswith(API + '/instances/' + own + '/')
        attachment = target.startswith(STORAGE) and target[len(STORAGE):] in SAVED.get('attachments', {}).values()
        assert creating_instance or own_business or attachment, 'write outside M4-01 fixture refused'
    payload = (json.dumps(body, ensure_ascii=False).encode('utf-8')
               if body is not None and content_type == 'application/json-patch+json' else body)
    status, value = request(method, target, payload, user=user, content_type=content_type)
    CHECKS.append({'check': label, 'status': status, 'passed': status in statuses})
    if status not in statuses:
        if SAVED is not None and not SAVED.get('complete'):
            SAVED['httpFailure'] = {'step': STEP, 'check': label, 'status': status}
            save()
        raise AssertionError(f'{label}: expected {statuses}, got {status}')
    return value


def rid(name):
    if name not in SAVED['requests']:
        SAVED['requests'][name] = str(uuid.uuid4())
        save()
    return SAVED['requests'][name]


def create_once(name, target, body, owner):
    if name not in SAVED:
        SAVED[name] = call('POST', target, {**body, 'requestId': rid(name)}, owner,
                           (201,), 'create M4-01 ' + name)
        save()
    return SAVED[name]


def upload_once(name, owner, color):
    if name not in SAVED['attachments']:
        uploaded = upload_fixture(owner, png_fixture(*color), 'image/png', 'png')
        SAVED['attachments'][name] = uploaded['metadata']['name']
        save()
    return SAVED['attachments'][name]


def design(owner, name):
    return call('GET', path('carddesigns', SAVED[name]['cardDesignId']), user=owner,
                label='read ' + name)


def batch(owner, name):
    return call('GET', path('cardbatches', SAVED[name]['batchId']), user=owner,
                label='read ' + name)


def card(owner, name):
    return call('GET', path('cards', SAVED[name]['cardId']), user=owner,
                label='read ' + name)


def update_design(owner, fixture_name, **changes):
    current = design(owner, fixture_name)
    target = {**{field: current[field] for field in ('name', 'purpose', 'designVersion', 'enabled')},
              'imageAttachmentName': current['image']['attachmentName'] if current['image'] else None,
              **changes}
    if all(current.get(key) == value for key, value in target.items() if key != 'imageAttachmentName') \
            and (current['image']['attachmentName'] if current['image'] else None) == target['imageAttachmentName']:
        return current
    return call('PUT', path('carddesigns', current['cardDesignId']),
                {'version': current['version'], **target}, owner, label='update ' + fixture_name)


def update_batch(owner, fixture_name, **changes):
    current = batch(owner, fixture_name)
    target = {**{field: current[field] for field in ('name', 'totalQuantity',
                                                   'initialAvailable', 'enabled')}, **changes}
    if all(current.get(key) == value for key, value in target.items() if key != 'reason'):
        return current
    return call('PUT', path('cardbatches', current['batchId']),
                {'version': current['version'], **target}, owner, label='update ' + fixture_name)


def delete_once(owner, kind, name, identifier):
    current = call('GET', path(kind, SAVED[name][identifier]), user=owner,
                   label='read before soft delete ' + name)
    if current['deleted']:
        return current
    return call('POST', path(kind, current[identifier]) + '/soft-delete',
                {'version': current['version']}, owner, label='soft delete ' + name)


def qso_body(instance, call_sign):
    return {'activityId': instance['defaultActivity']['activityId'],
            'stationCallsign': 'BI1M401', 'call': call_sign,
            'qsoDate': '2026-10-23', 'timeOn': '12:34', 'mode': 'SSB',
            'band': '20m', 'freq': '14.250', 'myCity': '北京', 'qth': '上海'}


def snapshot(owner):
    result = {'order': call('GET', path('carddesign-order'), user=owner, label='snapshot order')}
    for name in ('designA', 'designBoth', 'designEye', 'designDisabled', 'designNew'):
        if name in SAVED:
            result[name] = design(owner, name)
    for name in ('batchA', 'batchBoth', 'batchDisabled', 'batchDisabledDesign'):
        if name in SAVED:
            result[name] = batch(owner, name)
    for name in ('cardA', 'cardB', 'cardBoth'):
        if name in SAVED:
            result[name] = card(owner, name)
    return result


def smoke(admin, users, foreign_instance_id, resume):
    global SAVED, STEP
    owner, operator = users['owner'], users['operator']
    if FIXTURE.exists():
        SAVED = read(FIXTURE)
        assert resume and not SAVED['complete'] and SAVED['base'] == BASE, 'fixture frozen or resume missing'
    else:
        assert not resume, 'no partial fixture to resume'
        SAVED = {'base': BASE, 'complete': False, 'phase': 0, 'requests': {},
                 'attachments': {}, 'foreignInstanceId': foreign_instance_id}
        save()

    STEP = 'isolated instance, attachments, designs, batches'
    if SAVED['phase'] < 1:
        instance = create_once('instance', API + '/instances', {'callsign': 'BI1M401'}, owner)
        image_a = upload_once('imageA', owner, (31, 82, 161))
        upload_once('imageB', owner, (161, 64, 31))
        design_a = create_once('designA', path('carddesigns'),
            {'name': 'M401 图案 A', 'purpose': 'QSL', 'designVersion': 'v1',
             'enabled': True, 'imageAttachmentName': image_a}, owner)
        design_both = create_once('designBoth', path('carddesigns'),
            {'name': 'M401 兼用', 'purpose': 'BOTH'}, owner)
        create_once('designEye', path('carddesigns'),
            {'name': 'M401 眼球', 'purpose': 'EYEBALL'}, owner)
        create_once('designDisabled', path('carddesigns'),
            {'name': 'M401 停用', 'enabled': False}, owner)
        create_once('batchA', path('cardbatches'),
            {'cardDesignId': design_a['cardDesignId'], 'name': 'M401 批次 A',
             'totalQuantity': 4, 'initialAvailable': 3}, owner)
        create_once('batchBoth', path('cardbatches'),
            {'cardDesignId': design_both['cardDesignId'], 'name': 'M401 兼用批次',
             'totalQuantity': 2, 'initialAvailable': 2}, owner)
        create_once('batchDisabled', path('cardbatches'),
            {'cardDesignId': design_a['cardDesignId'], 'name': 'M401 停用批次',
             'totalQuantity': 2, 'initialAvailable': 2, 'enabled': False}, owner)
        check(instance['callsignId'] and design_a['purpose'] == 'QSL'
              and design_both['purpose'] == 'BOTH', 'isolated stock purpose and defaults persist')
        SAVED['phase'] = 1
        save()

    STEP = 'QSL selection, snapshots, image versions, creation retry'
    if SAVED['phase'] < 2:
        qso_a = create_once('qsoA', path('qsos'), qso_body(SAVED['instance'], 'BG4M401'), owner)
        first = create_once('cardA', path('cards'),
            {'batchId': SAVED['batchA']['batchId'], 'qsoIds': [qso_a['qsoId']]}, owner)
        image_a = SAVED['attachments']['imageA']
        image_b = SAVED['attachments']['imageB']
        check(first['image']['attachmentName'] == image_a, 'first card freezes image A')
        if not SAVED.get('imageBVerified'):
            changed = update_design(owner, 'designA', name='M401 图案 B', designVersion='v2',
                                    imageAttachmentName=image_b)
            check(changed['image']['attachmentName'] == image_b, 'design switches to image B')
            original = {'requestId': rid('designA'), 'name': 'M401 图案 A',
                        'purpose': 'QSL', 'designVersion': 'v1', 'enabled': True,
                        'imageAttachmentName': image_a}
            replay = call('POST', path('carddesigns'), original, owner, (201,),
                          'original create retry after edit')
            check(replay == changed, 'original request returns edited design without rollback')
            qso_b = create_once('qsoB', path('qsos'), qso_body(SAVED['instance'], 'BG4M402'), owner)
            second = create_once('cardB', path('cards'),
                {'batchId': SAVED['batchA']['batchId'], 'qsoIds': [qso_b['qsoId']]}, owner)
            check(second['image']['attachmentName'] == image_b
                  and card(owner, 'cardA')['image']['attachmentName'] == image_a,
                  'new card uses B while existing card retains A')
            SAVED['imageBVerified'] = True
            save()
        cleared = update_design(owner, 'designA', imageAttachmentName=None)
        check(cleared['image'] is None and card(owner, 'cardB')['image']['attachmentName'] == image_b,
              'clear current image keeps previous card snapshots')
        for image_name in (image_a, image_b):
            call('DELETE', STORAGE + image_name, user=admin, statuses=(403,),
                 label='ever referenced image cannot be deleted')
        SAVED['phase'] = 2
        save()

    STEP = 'quantity and lifecycle limits'
    if SAVED['phase'] < 3:
        stock = batch(owner, 'batchA')
        check(stock['occupied'] == 2 and stock['available'] == 1,
              'unreleased cards derive occupied and available stock')
        call('PUT', path('cardbatches', stock['batchId']),
             {'version': stock['version'], 'name': stock['name'], 'totalQuantity': 4,
              'initialAvailable': 1, 'enabled': True, 'reason': 'invalid under occupied'},
             owner, (409,), 'occupied exceeds requested initial stock')
        changed = update_batch(owner, 'batchA', totalQuantity=3, initialAvailable=2,
                               reason='M401 实物盘点')
        check(changed['occupied'] == 2 and changed['available'] == 0,
              'legal quantity edit uses current occupancy')
        audit_day = changed['updatedAt'][:10]
        history = call('GET', path('audit') + '?date=' + audit_day
            + '&objectId=' + changed['batchId'] + '&page=1&size=100',
            user=owner, label='read batch quantity audit')
        updates = [event for event in history['items'] if event['action'] == 'UPDATE']
        check(any({change['field']: (change['before'], change['after'])
                   for change in event['changes']}.get('quantityReason') == (None, 'M401 实物盘点')
                  for event in updates), 'batch quantity audit records optional reason with before and after')
        original_batch = {'requestId': rid('batchA'), 'cardDesignId': SAVED['designA']['cardDesignId'],
                          'name': 'M401 批次 A', 'totalQuantity': 4, 'initialAvailable': 3}
        check(call('POST', path('cardbatches'), original_batch, owner, (201,),
                   'original batch retry after edit') == changed,
              'original batch request returns current edited values')
        qso_c = create_once('qsoC', path('qsos'), qso_body(SAVED['instance'], 'BG4M403'), owner)
        card_both = create_once('cardBoth', path('cards'),
            {'batchId': SAVED['batchBoth']['batchId'], 'qsoIds': [qso_c['qsoId']]}, owner)
        check(card_both['cardDesignId'] == SAVED['designBoth']['cardDesignId'],
              'BOTH purpose permits QSL card creation')
        disabled = update_batch(owner, 'batchBoth', enabled=False)
        qso_d = create_once('qsoD', path('qsos'), qso_body(SAVED['instance'], 'BG4M404'), owner)
        call('POST', path('cards'), {'requestId': rid('blockedDisabledBatch'),
             'batchId': disabled['batchId'], 'qsoIds': [qso_d['qsoId']]}, owner, (409,),
             'disabled batch blocks new card')
        disabled_design_batch = create_once('batchDisabledDesign', path('cardbatches'),
            {'cardDesignId': SAVED['designDisabled']['cardDesignId'],
             'name': 'M401 停用卡款批次', 'totalQuantity': 1, 'initialAvailable': 1}, owner)
        call('POST', path('cards'), {'requestId': rid('blockedDisabledDesign'),
             'batchId': disabled_design_batch['batchId'], 'qsoIds': [qso_d['qsoId']]},
             owner, (409,), 'disabled design blocks new card')
        call('POST', path('cardbatches'), {'requestId': rid('eyeBatch'),
             'cardDesignId': SAVED['designEye']['cardDesignId'], 'name': 'M401 眼球批次',
             'totalQuantity': 1, 'initialAvailable': 1}, owner, (201,), 'eye batch may be maintained')
        eye_batch = call('GET', path('cardbatches') + '?cardDesignId=' + SAVED['designEye']['cardDesignId'],
                         user=owner, label='find eye batch')
        check(eye_batch['total'] >= 1, 'eye-only stock remains manageable')
        call('POST', path('cards'), {'requestId': rid('blockedEye'),
             'batchId': eye_batch['items'][0]['batchId'], 'qsoIds': [qso_d['qsoId']]}, owner, (409,),
             'eye-only design blocks QSL creation')
        SAVED['phase'] = 3
        save()

    STEP = 'drag ordering and scope checks'
    if SAVED['phase'] < 4:
        order_path = path('carddesign-order')
        order = call('GET', order_path, user=owner, label='read current design order')
        ids = [item['cardDesignId'] for item in order['items']]
        check(len(ids) >= 4 and len(ids) == len(set(ids)), 'order includes all visible designs once')
        if 'desiredOrder' not in SAVED:
            SAVED['desiredOrder'] = list(reversed(ids))
            save()
        desired = SAVED['desiredOrder']
        if not SAVED.get('orderVerified'):
            if ids != desired:
                order = call('PUT', order_path, {'version': order['version'], 'designIds': desired},
                             owner, label='drag card design order')
            check([item['cardDesignId'] for item in order['items']] == desired,
                  'drag order persists as one catalog revision')
            call('PUT', order_path, {'version': order['version'], 'designIds': desired[:-1]},
                 owner, (409,), 'missing design rejected')
            call('PUT', order_path, {'version': order['version'],
                 'designIds': desired[:-1] + [desired[0]]},
                 owner, (400,), 'duplicate design rejected')
            call('PUT', order_path, {'version': order['version'],
                 'designIds': desired[:-1] + ['foreign-design']},
                 owner, (409,), 'foreign design rejected')
            SAVED['orderVerified'] = True
            save()
        new_design = create_once('designNew', path('carddesigns'), {'name': 'M401 新卡款'}, owner)
        latest = call('GET', order_path, user=owner, label='read order after new design')
        check(latest['items'][-1]['cardDesignId'] == new_design['cardDesignId'],
              'new design appends after dragged sequence')
        listed = call('GET', path('carddesigns') + '?page=1&size=100', user=owner,
                      label='read paginated design directory')
        check([item['cardDesignId'] for item in listed['items']] ==
              [item['cardDesignId'] for item in latest['items']],
              'directory follows persisted drag order before paging')
        SAVED['phase'] = 4
        save()

    STEP = 'soft delete, visibility, attachment metadata'
    if SAVED['phase'] < 5:
        deleted = delete_once(owner, 'carddesigns', 'designBoth', 'cardDesignId')
        if not batch(owner, 'batchBoth')['deleted']:
            reenabled = update_batch(owner, 'batchBoth', enabled=True)
            call('POST', path('cards'), {'requestId': rid('blockedDeletedDesignCard'),
                 'batchId': reenabled['batchId'], 'qsoIds': [SAVED['qsoD']['qsoId']]},
                 owner, (409,), 'deleted design blocks new card on existing batch')
        deleted_batch = delete_once(owner, 'cardbatches', 'batchBoth', 'batchId')
        check(deleted['deleted'] and deleted_batch['deleted'], 'soft deleted objects retain stable IDs')
        existing = card(owner, 'cardBoth')
        if existing['stage'] == 'CREATION':
            existing = call('POST', path('cards', existing['cardId']) + '/complete',
                {'version': existing['version'], 'method': 'HANDWRITTEN'}, owner,
                label='complete existing card after stock soft delete')
        check(existing['stage'] == 'MADE' and existing['cardDesignId'] == deleted['cardDesignId'],
              'stock soft deletion does not interrupt existing card production')
        visible_designs = call('GET', path('carddesigns') + '?size=100', user=owner,
                               label='list visible card designs')
        hidden_designs = call('GET', path('carddesigns') + '?deleted=true&size=100', user=owner,
                              label='list deleted card designs as manager')
        selectable = call('GET', path('carddesigns') + '?selectable=true&size=100', user=owner,
                          label='list QSL selectable card designs')
        visible_ids = {item['cardDesignId'] for item in visible_designs['items']}
        hidden_ids = {item['cardDesignId'] for item in hidden_designs['items']}
        selectable_ids = {item['cardDesignId'] for item in selectable['items']}
        check(deleted['cardDesignId'] not in visible_ids and deleted['cardDesignId'] in hidden_ids
              and SAVED['designA']['cardDesignId'] in selectable_ids
              and SAVED['designEye']['cardDesignId'] not in selectable_ids
              and SAVED['designDisabled']['cardDesignId'] not in selectable_ids,
              'design lists distinguish visible, hidden and QSL selectable records')
        visible_batches = call('GET', path('cardbatches') + '?size=100', user=owner,
                               label='list visible batches')
        hidden_batches = call('GET', path('cardbatches') + '?deleted=true&size=100', user=owner,
                              label='list deleted batches as manager')
        check(deleted_batch['batchId'] not in {item['batchId'] for item in visible_batches['items']}
              and deleted_batch['batchId'] in {item['batchId'] for item in hidden_batches['items']},
              'batch lists exclude deleted by default and expose them to manager')
        call('POST', path('cardbatches'), {'requestId': rid('blockedDeletedDesign'),
             'cardDesignId': deleted['cardDesignId'], 'name': '不能新增',
             'totalQuantity': 1, 'initialAvailable': 1}, owner, (409,),
             'deleted design blocks new batch')
        for resource, identifier in (('carddesigns', deleted['cardDesignId']),
                                     ('cardbatches', deleted_batch['batchId'])):
            call('GET', path(resource, identifier), user=operator, statuses=(403,),
                 label='unshared operator cannot read deleted stock')
        for resource in ('carddesigns', 'cardbatches'):
            call('GET', path(resource) + '?deleted=true', user=operator, statuses=(403,),
                 label='unshared operator cannot list deleted stock')
        foreign = API + '/instances/' + SAVED['foreignInstanceId']
        call('GET', foreign + '/carddesigns/' + SAVED['designA']['cardDesignId'],
             user=owner, statuses=(403, 404), label='design cannot cross instance scope')
        call('GET', foreign + '/cardbatches/' + SAVED['batchA']['batchId'],
             user=owner, statuses=(403, 404), label='batch cannot cross instance scope')
        for image_name in SAVED['attachments'].values():
            attachment_path = STORAGE + image_name
            native = call('GET', attachment_path, user=admin, label='read retained attachment')
            labels = native['metadata'].get('labels') or {}
            if labels.get('m401') != 'retained':
                patch = [{'op': 'add', 'path': '/metadata/labels', 'value': {**labels, 'm401': 'retained'}},
                         {'op': 'add', 'path': '/spec/displayName', 'value': 'M401 retained image'}]
                call('PATCH', attachment_path, patch, admin, label='rename and label retained attachment',
                     content_type='application/json-patch+json')
            updated = call('GET', attachment_path, user=admin, label='read renamed retained attachment')
            check(updated['metadata']['labels']['m401'] == 'retained'
                  and updated['spec']['displayName'] == 'M401 retained image',
                  'ordinary attachment name and label remain editable')
        SAVED['phase'] = 5
        save()

    STEP = 'freeze restart snapshot'
    if SAVED['phase'] < 6:
        SAVED['snapshot'] = snapshot(owner)
        SAVED['phase'] = 6
        SAVED['complete'] = True
        save()
        check(True, 'M4-01 business snapshot frozen for ordinary-package restart readback')


def readback(admin, users):
    global SAVED, STEP
    SAVED = read(FIXTURE)
    assert SAVED['complete'] and SAVED['base'] == BASE, 'complete frozen M4-01 fixture required'
    STEP = 'ordinary-package restart readback'
    actual = snapshot(users['owner'])
    for name, expected in SAVED['snapshot'].items():
        check(actual[name] == expected, 'restart preserves ' + name)
    colors = {'imageA': (31, 82, 161), 'imageB': (161, 64, 31)}
    for label, image_name in SAVED['attachments'].items():
        call('DELETE', STORAGE + image_name, user=admin, statuses=(403,),
             label='restart retains image deletion guard')
        attachment = call('GET', STORAGE + image_name, user=admin,
                          label='restart reads retained attachment')
        link = urlsplit(attachment['status']['permalink'])
        assert link.hostname in (None, 'localhost', '127.0.0.1') and link.port in (None, 8091)
        assert link.path.startswith('/upload/')
        with urllib.request.urlopen(BASE + link.path, timeout=30) as response:
            check(response.status == 200 and response.read() == png_fixture(*colors[label]),
                  'restart preserves original bytes of ' + label)


def main():
    global STEP, SAVED, FIXTURE
    sys.stdout.reconfigure(encoding='utf-8')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=('smoke', 'readback'))
    parser.add_argument('--resume', action='store_true')
    parser.add_argument('--run', default='main', help='distinct saved run; never overwrites completed fixtures')
    args = parser.parse_args()
    if not re.fullmatch(r'[a-z0-9-]+', args.run):
        parser.error('--run must contain only lowercase letters, digits and hyphens')
    if args.run != 'main':
        FIXTURE = ROOT / ('.dev/m4-01-' + args.run + '-fixture.json')
    passed = False
    try:
        state = read(STATE)
        source = read(ROOT / '.dev/m2-03-fixture.json')
        assert state['base'] == source['base'] == BASE == 'http://127.0.0.1:8091'
        assert not args.resume or args.mode == 'smoke', '--resume only applies to smoke'
        if args.mode == 'smoke':
            smoke(state['admin'], source['users'], source['instanceId'], args.resume)
        else:
            readback(state['admin'], source['users'])
        passed = True
    except Exception as error:
        if SAVED is not None and not SAVED.get('complete'):
            SAVED['failure'] = {'step': STEP, 'type': type(error).__name__, 'message': str(error)}
            save()
        print('FAIL:', args.mode, type(error).__name__, '(details in private fixture)', flush=True)
    finally:
        now = datetime.now(timezone.utc)
        report = {'target': 'isolated Halo 8091', 'recordedAt': now.isoformat(),
                  'mode': args.mode, 'run': args.run, 'step': STEP, 'passed': passed,
                  'checkCount': len(CHECKS), 'passedCheckCount': sum(item['passed'] for item in CHECKS),
                  'checks': CHECKS}
        public_text = json.dumps(report, ensure_ascii=False).lower()
        assert all(secret not in public_text for secret in ('password', 'token', 'cookie')), \
            'public evidence must not contain credential or token details'
        report_path = ROOT / f'docs/delivery/evidence/m4-01-http-{args.mode}-{args.run}.json'
        if report_path.exists():
            report_path = report_path.with_name(report_path.stem + '-'
                + now.strftime('%Y%m%dT%H%M%S%fZ') + '.json')
        write_json(report_path, report)
    if not passed:
        raise SystemExit(1)


if __name__ == '__main__':
    main()
