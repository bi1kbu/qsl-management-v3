"""M4-02 isolated HTTP smoke for Halo at 127.0.0.1:8091.

Run ``smoke`` once and ``smoke --resume`` after an interrupted run. Run
``readback`` only after the ordinary package has actually restarted. The script
creates a separate BI1M402 instance and keeps all business fixtures in .dev;
public evidence contains check labels and HTTP status codes only.
"""

import argparse
from datetime import datetime, timezone
import json
import re
import sys
import time
import uuid

from m0_smoke import API, BASE, ROOT, STATE, request
from m1_01_smoke import write_json


FIXTURE = ROOT / '.dev/m4-02-fixture.json'
EVIDENCE = ROOT / 'docs/delivery/evidence'
CHECKS = []
STEP = 'initialization'
SAVED = None
WRITE_ALLOWLIST = None


def read(path):
    return json.loads(path.read_text(encoding='utf-8'))


def save():
    write_json(FIXTURE, SAVED)


def check(condition, label):
    CHECKS.append({'check': label, 'status': 'pass' if condition else 'fail', 'passed': bool(condition)})
    if not condition:
        raise AssertionError(label)
    print('PASS:', label, flush=True)


def base():
    return API + '/instances/' + SAVED['instance']['callsignId']


def path(kind, name=None):
    value = base() + '/' + kind
    return value if name is None else value + '/' + name


def call(method, target, body=None, user=None, statuses=(200,), label='M4-02 HTTP'):
    if method != 'GET':
        creating_instance = (method == 'POST' and target == API + '/instances'
                             and isinstance(body, dict) and body.get('callsign') == 'BI1M402')
        own_business = WRITE_ALLOWLIST is not None and target.startswith(WRITE_ALLOWLIST + '/')
        assert creating_instance or own_business, 'M4-02 smoke refuses writes outside its new instance'
    status, value = request(method, target, body, user=user)
    CHECKS.append({'check': label, 'status': status, 'passed': status in statuses})
    if status not in statuses:
        if SAVED is not None and not SAVED.get('complete'):
            SAVED['httpFailure'] = {'step': STEP, 'check': label, 'status': status, 'response': value}
            save()
        raise AssertionError(f'{label}: expected {statuses}, got {status}')
    return value


def request_id(name):
    if name not in SAVED['requests']:
        SAVED['requests'][name] = str(uuid.uuid4())
        save()
    return SAVED['requests'][name]


def create_once(name, target, body, owner):
    if name not in SAVED['objects']:
        result = call('POST', target, {**body, 'requestId': request_id(name)}, owner,
                      (201,), 'create ' + name)
        SAVED['objects'][name] = result
        save()
    return SAVED['objects'][name]


def design(owner):
    return call('GET', path('carddesigns', SAVED['design']['cardDesignId']), user=owner,
                label='read capacity design')


def batch(owner):
    return call('GET', path('cardbatches', SAVED['batch']['batchId']), user=owner,
                label='read smoke batch')


def stock_versions(owner):
    current_design, current_batch = design(owner), batch(owner)
    return current_design, current_batch, {
        'designVersion': current_design['version'], 'batchVersion': current_batch['version']}


def update_design(owner, **changes):
    current = design(owner)
    target = {field: current[field] for field in
              ('name', 'purpose', 'designVersion', 'enabled', 'qsoCapacity')}
    target['imageAttachmentName'] = current['image']['attachmentName'] if current['image'] else None
    target.update(changes)
    if all(current.get(key) == value for key, value in target.items()
           if key != 'imageAttachmentName') and \
            (current['image']['attachmentName'] if current['image'] else None) == target['imageAttachmentName']:
        return current
    return call('PUT', path('carddesigns', current['cardDesignId']),
                {'version': current['version'], **target}, owner, label='update smoke design')


def update_batch(owner, **changes):
    current = batch(owner)
    target = {field: current[field] for field in
              ('name', 'totalQuantity', 'initialAvailable', 'enabled')}
    target.update(changes)
    if all(current.get(key) == value for key, value in target.items()):
        return current
    return call('PUT', path('cardbatches', current['batchId']),
                {'version': current['version'], **target}, owner, label='update smoke batch')


def qso_body(instance, station, call_sign, time_on, **changes):
    return {'activityId': instance['defaultActivity']['activityId'],
            'stationCallsign': station, 'call': call_sign, 'qsoDate': '2026-10-23',
            'timeOn': time_on, 'mode': 'SSB', 'band': '20m', 'freq': '14.250',
            'myCity': '合成地点 A', 'qth': '合成地点 B', **changes}


def create_qso(owner, name, station, call_sign, time_on):
    if name in SAVED['qsos']:
        return SAVED['qsos'][name]
    result = create_once(name, path('qsos'), qso_body(SAVED['instance'], station,
        call_sign, time_on), owner)
    SAVED['qsos'][name] = result
    save()
    return result


def get_qso(owner, name):
    return call('GET', path('qsos', SAVED['qsos'][name]['qsoId']), user=owner,
                label='read ' + name)


def edit_qso(owner, name, **changes):
    current = get_qso(owner, name)
    fields = ('qsoDate', 'timeOn', 'stationCallsign', 'call', 'mode', 'band', 'freq',
              'myCity', 'myGridsquare', 'qth', 'address', 'gridsquare', 'callSubject',
              'myRig', 'myAntenna', 'myFeedline', 'txPwr', 'rig', 'antenna', 'feedline',
              'rxPwr', 'details')
    body = {field: current.get(field) for field in fields}
    body.update({'version': current['version'], 'confirmIncomplete': True, **changes})
    return call('PUT', path('qsos', current['qsoId']), body, owner,
                label='edit ' + name)


def card(owner, card_id, label='read card'):
    return call('GET', path('cards', card_id), user=owner, label=label)


def create_card(owner, name, qso_names, statuses=(201,)):
    ids = [SAVED['qsos'][item]['qsoId'] for item in qso_names]
    return call('POST', path('cards'), {'requestId': request_id(name),
        'batchId': SAVED['batch']['batchId'], 'qsoIds': ids}, owner, statuses,
        'create card ' + name)


def task_path(task_id=None):
    value = path('card-builds')
    return value if task_id is None else value + '/' + task_id


def task(owner, name):
    return call('GET', task_path(SAVED['tasks'][name]['id']), user=owner,
                label='read task ' + name)


def task_items(owner, name):
    result = call('GET', task_path(SAVED['tasks'][name]['id']) + '/items?page=1&size=100',
                  user=owner, label='read task items ' + name)
    return result['items']


def create_task(owner, name, qso_names, scope='SELECTED', filters=None):
    if name in SAVED['tasks']:
        return task(owner, name)
    body = {'requestId': request_id('task-' + name), 'batchId': SAVED['batch']['batchId'],
            'scope': scope}
    if scope == 'SELECTED':
        body['qsoIds'] = [SAVED['qsos'][item]['qsoId'] for item in qso_names]
    elif filters is not None:
        body['filters'] = filters
    result = call('POST', task_path(), body, owner, (200,), 'preview task ' + name)
    SAVED['tasks'][name] = {'id': result['id'], 'qsoNames': list(qso_names), 'scope': scope}
    save()
    return result


def wait_task(owner, name, timeout=90):
    deadline = time.monotonic() + timeout
    latest = task(owner, name)
    while latest['state'] not in ('COMPLETED', 'PAUSED') and time.monotonic() < deadline:
        time.sleep(0.5)
        latest = task(owner, name)
    check(latest['state'] in ('COMPLETED', 'PAUSED'), 'task reaches a durable terminal or paused state: ' + name)
    return latest


def task_preview_cards(owner, name):
    result = task_items(owner, name)
    return result


def confirm_task(owner, name):
    current = task(owner, name)
    if current['state'] == 'DRAFT':
        _, _, versions = stock_versions(owner)
        current = call('POST', task_path(current['id']) + '/confirm',
            {'version': current['version'], **versions}, owner, (200,), 'confirm task ' + name)
    SAVED['tasks'][name]['confirmed'] = True
    save()
    return wait_task(owner, name)


def continue_task(owner, name, statuses=(200,)):
    current = task(owner, name)
    stock = current.get('currentStock') or current.get('stock')
    body = {'version': current['version'],
            'designVersion': stock['design']['version'],
            'batchVersion': stock['batch']['version']}
    return call('POST', task_path(current['id']) + '/continue', body, owner,
                statuses, 'continue task ' + name)


def card_body_from_snapshot(snapshot, version, change=None):
    fields = ('qsoDate', 'timeOn', 'stationCallsign', 'call', 'mode', 'band', 'freq',
              'myCity', 'myGridsquare', 'qth', 'address', 'gridsquare', 'callSubject',
              'myRig', 'myAntenna', 'myFeedline', 'txPwr', 'rig', 'antenna', 'feedline',
              'rxPwr', 'details')
    body = {field: snapshot.get(field) for field in fields}
    body.update({'version': version, 'confirmIncomplete': True})
    if change:
        body.update(change)
    return body


def check_items(owner, name, expectations):
    items = task_items(owner, name)
    by_qso = {}
    for item in items:
        for hint in item['qsos']:
            by_qso.setdefault(hint['qsoId'], []).append(item)
    for qso_name, expected in expectations.items():
        qso_id = SAVED['qsos'][qso_name]['qsoId']
        found = by_qso.get(qso_id, [])
        if expected == 'SKIPPED':
            check(len(found) == 1 and found[0]['state'] == 'SKIPPED',
                  qso_name + ' is excluded from card creation')
        elif expected == 'CREATED':
            check(len(found) == 1 and found[0]['state'] == 'CREATED' and found[0]['cardId'],
                  qso_name + ' belongs to one created physical card')
    return items


def save_task_cards(owner, name):
    result = task_items(owner, name)
    for item in result:
        if item['state'] == 'CREATED' and item.get('cardId'):
            SAVED['cards'].setdefault(item['cardId'], card(owner, item['cardId'],
                'freeze ' + name + ' card'))
    save()


def ensure_task(owner, name, qso_names, mutate_qso=None, change_stock=None, shrink=False):
    current = create_task(owner, name, qso_names)
    current = task(owner, name)
    if current['state'] == 'DRAFT':
        if mutate_qso and not SAVED['tasks'][name].get('qsoChanged'):
            edit_qso(owner, mutate_qso, qth='批量预览后更正的合成地点')
            SAVED['tasks'][name]['qsoChanged'] = True
            save()
        if change_stock and not SAVED['tasks'][name].get('stockChanged'):
            update_design(owner, name='M402 卡款已变更')
            update_batch(owner, name='M402 批次已变更')
            SAVED['tasks'][name]['stockChanged'] = True
            save()
        if shrink and not SAVED['tasks'][name].get('capacityShrunk'):
            update_design(owner, qsoCapacity=1)
            SAVED['tasks'][name]['capacityShrunk'] = True
            save()
        current = confirm_task(owner, name)
    else:
        current = wait_task(owner, name)

    if change_stock and current['state'] == 'PAUSED':
        check(current['currentStock']['design']['name'] == 'M402 卡款已变更'
              and current['currentStock']['batch']['name'] == 'M402 批次已变更',
              'task pauses after card design and batch versions change')
        if not SAVED['tasks'][name].get('resumed'):
            resumed = continue_task(owner, name)
            check(resumed['state'] in ('RUNNING', 'COMPLETED'),
                  'task continues after current design and batch versions are supplied')
            SAVED['tasks'][name]['resumed'] = True
            save()
            current = wait_task(owner, name)
        else:
            current = wait_task(owner, name)
    if shrink and current['state'] == 'PAUSED' and not SAVED['tasks'][name].get('shrinkRejected'):
        continue_task(owner, name, statuses=(409,))
        check(True, 'capacity shrink rejects original planned card')
        SAVED['tasks'][name]['shrinkRejected'] = True
        save()
    return current


def setup(owner):
    global WRITE_ALLOWLIST
    if 'instance' not in SAVED:
        SAVED['instance'] = call('POST', API + '/instances',
            {'requestId': request_id('instance'), 'callsign': 'BI1M402'}, owner,
            (201,), 'create isolated BI1M402 instance')
        WRITE_ALLOWLIST = API + '/instances/' + SAVED['instance']['callsignId']
        save()
    else:
        WRITE_ALLOWLIST = API + '/instances/' + SAVED['instance']['callsignId']

    if 'design' not in SAVED:
        SAVED['design'] = create_once('design', path('carddesigns'),
            {'name': 'M402 双 QSO 卡款', 'purpose': 'QSL', 'qsoCapacity': 2,
             'enabled': True}, owner)
        save()
    if 'batch' not in SAVED:
        SAVED['batch'] = create_once('batch', path('cardbatches'),
            {'cardDesignId': SAVED['design']['cardDesignId'], 'name': 'M402 充足库存批次',
             'totalQuantity': 100, 'initialAvailable': 100}, owner)
        save()


def smoke(admin, users, foreign_fixture, resume):
    global SAVED, STEP, WRITE_ALLOWLIST
    owner, operator = users['owner'], users['operator']
    if FIXTURE.exists():
        SAVED = read(FIXTURE)
        assert resume and not SAVED.get('complete') and SAVED['base'] == BASE, \
            'fixture exists; use --resume only for an incomplete M4-02 run'
    else:
        assert not resume, 'no incomplete fixture to resume'
        SAVED = {'base': BASE, 'complete': False, 'phase': 0, 'requests': {},
                 'objects': {}, 'qsos': {}, 'cards': {}, 'tasks': {},
                 'foreignInstanceId': foreign_fixture['instanceId'],
                 'foreignQsoId': foreign_fixture['qsoId']}
        save()

    STEP = 'isolated instance, capacity-two card design and ample batch'
    setup(owner)
    if SAVED['phase'] < 1:
        current_design, current_batch = design(owner), batch(owner)
        check(current_design['qsoCapacity'] == 2 and current_batch['available'] >= 50,
              'capacity two design and sufficient inventory are available')
        SAVED['phase'] = 1
        save()

    STEP = 'single multi-QSO create, retry, per-snapshot edit and rejects'
    if SAVED['phase'] < 2:
        create_qso(owner, 'singleA', 'BI1M402', 'BG4M402', '09:00')
        create_qso(owner, 'singleB', 'BI1M402', 'BG4M402', '09:01')
        create_qso(owner, 'singleOther', 'BI1M402', 'BG4M402', '09:02')
        create_qso(owner, 'overA', 'BI1M402', 'BG4M404', '09:03')
        create_qso(owner, 'overB', 'BI1M402', 'BG4M404', '09:04')
        create_qso(owner, 'overC', 'BI1M402', 'BG4M404', '09:05')
        create_qso(owner, 'differentA', 'BI1M402', 'BG4M406', '09:06')
        create_qso(owner, 'differentB', 'BI1M402', 'BG4M407', '09:07')
        before = batch(owner)
        created = create_card(owner, 'singleMultiCard', ['singleA', 'singleB'])
        SAVED['cards'][created['cardId']] = created
        save()
        replay = create_card(owner, 'singleMultiCard', ['singleA', 'singleB'])
        after = batch(owner)
        check(replay['cardId'] == created['cardId'] and after['occupied'] == before['occupied'] + 1
              and after['available'] == before['available'] - 1,
              'two-QSO card occupies one card and repeated request does not double-count')

        before_card = card(owner, created['cardId'], 'read before snapshot edit')
        before_qso = get_qso(owner, 'singleA')
        untouched_snapshot = next(item for item in before_card['qsoSnapshots']
                                  if item['qsoId'] == SAVED['qsos']['singleB']['qsoId'])
        first_snapshot = next(item for item in before_card['qsoSnapshots']
                              if item['qsoId'] == SAVED['qsos']['singleA']['qsoId'])
        edited = call('PUT', path('cards', created['cardId']) + '/qsos/'
            + SAVED['qsos']['singleA']['qsoId'],
            card_body_from_snapshot(first_snapshot, before_card['version'],
                                    {'qth': '只改第一条卡片快照'}), owner,
            label='edit one selected card snapshot')
        after_qso = get_qso(owner, 'singleA')
        check(after_qso == before_qso
              and next(item for item in edited['qsoSnapshots']
                       if item['qsoId'] == SAVED['qsos']['singleA']['qsoId'])['qth'] == '只改第一条卡片快照'
              and next(item for item in edited['qsoSnapshots']
                       if item['qsoId'] == SAVED['qsos']['singleB']['qsoId']) == untouched_snapshot,
              'editing one card snapshot changes neither source QSO nor the other snapshot')
        SAVED['cards'][created['cardId']] = edited
        save()

        before = batch(owner)
        create_card(owner, 'rejectOverCapacity', ['overA', 'overB', 'overC'], (409,))
        check(batch(owner)['occupied'] == before['occupied'],
              'over-capacity card request changes no inventory')
        create_card(owner, 'rejectDifferentCalls', ['differentA', 'differentB'], (409,))
        create_card(owner, 'rejectOccupiedQso', ['singleA'], (409,))
        check(batch(owner)['occupied'] == before['occupied'],
              'different-call and already-occupied requests change no inventory')
        SAVED['phase'] = 2
        save()

    STEP = 'bulk capacity split, full-call grouping and missing-call exclusion'
    if SAVED['phase'] < 3:
        for name, station, other, time_on in (
            ('bulk1', 'BI1M402', 'BG4M402', '10:00'),
            ('bulk2', 'BI1M402', 'BG4M402', '10:01'),
            ('bulk3', 'BI1M402', 'BG4M402', '10:02'),
            ('ownSuffix', 'BI1M402/P', 'BG4M402', '10:03'),
            ('otherSuffix', 'BI1M402', 'BG4M402/P', '10:04'),
            ('missingCall', 'BI1M402', 'BG4M405', '10:05')):
            create_qso(owner, name, station, other, time_on)
        if not SAVED.get('missingCallCleared'):
            edit_qso(owner, 'missingCall', call=None, callSubject=None)
            SAVED['missingCallCleared'] = True
            save()
        if 'tasks' not in SAVED or 'capacitySplit' not in SAVED['tasks']:
            create_task(owner, 'capacitySplit',
                        ('bulk1', 'bulk2', 'bulk3', 'ownSuffix', 'otherSuffix', 'missingCall'))
        listed = call('GET', task_path() + '?page=1&size=20', user=owner,
                      label='list persisted card build tasks')
        check(any(item['id'] == SAVED['tasks']['capacitySplit']['id'] for item in listed['items']),
              'task listing returns the persisted preview')
        preview_items = task_preview_cards(owner, 'capacitySplit')
        bulk_ids = {SAVED['qsos'][name]['qsoId'] for name in ('bulk1', 'bulk2', 'bulk3')}
        bulk_items = [item for item in preview_items
                      if bulk_ids.intersection({qso['qsoId'] for qso in item['qsos']})]
        check(len(bulk_items) == 2 and sorted(len(item['qsos']) for item in bulk_items) == [1, 2],
              'three matching QSO split into two physical cards at capacity two')
        check(all({qso['stationCallsign'] for qso in item['qsos']} == {'BI1M402'}
                  and {qso['call'] for qso in item['qsos']} == {'BG4M402'} for item in bulk_items),
              'base full-call group keeps both callsigns exact')
        check(any(item['state'] == 'READY' and
                  {qso['stationCallsign'] for qso in item['qsos']} == {'BI1M402/P'}
                  for item in preview_items)
              and any(item['state'] == 'READY' and
                  {qso['call'] for qso in item['qsos']} == {'BG4M402/P'}
                  for item in preview_items),
              'own-call and counterpart suffixes form separate groups')
        check(any(item['state'] == 'SKIPPED' and any(qso['qsoId'] ==
                  SAVED['qsos']['missingCall']['qsoId'] for qso in item['qsos'])
                  for item in preview_items),
              'QSO missing a full callsign is excluded from card creation')
        completed = confirm_task(owner, 'capacitySplit')
        check(completed['state'] == 'COMPLETED', 'bulk capacity split task completes')
        check_items(owner, 'capacitySplit', {'bulk1': 'CREATED', 'bulk2': 'CREATED',
                    'bulk3': 'CREATED', 'ownSuffix': 'CREATED',
                    'otherSuffix': 'CREATED', 'missingCall': 'SKIPPED'})
        save_task_cards(owner, 'capacitySplit')

        create_qso(owner, 'filtered1', 'BI1M402', 'BG4M450', '10:30')
        create_qso(owner, 'filtered2', 'BI1M402', 'BG4M450', '10:31')
        create_task(owner, 'filterAll', ('filtered1', 'filtered2'), scope='FILTERED',
                    filters={'from': '2026-10-23', 'to': '2026-10-23', 'call': 'BG4M450'})
        filtered_preview = task(owner, 'filterAll')
        check(filtered_preview['scope'] == 'FILTERED' and filtered_preview['totalQsos'] == 2,
              'current filtered result selection captures all matching QSO records')
        filtered_done = confirm_task(owner, 'filterAll')
        check(filtered_done['state'] == 'COMPLETED', 'filtered-result task completes')
        check_items(owner, 'filterAll', {'filtered1': 'CREATED', 'filtered2': 'CREATED'})
        save_task_cards(owner, 'filterAll')
        SAVED['phase'] = 3
        save()

    STEP = 'stale QSO skips the entire card while other group succeeds'
    if SAVED['phase'] < 4:
        for name, other, time_on in (('stale1', 'BG4M410', '11:00'),
                                     ('stale2', 'BG4M410', '11:01'),
                                     ('freshGroup', 'BG4M411', '11:02')):
            create_qso(owner, name, 'BI1M402', other, time_on)
        create_task(owner, 'staleAndFresh', ('stale1', 'stale2', 'freshGroup'))
        completed = ensure_task(owner, 'staleAndFresh', ('stale1', 'stale2', 'freshGroup'),
                                 mutate_qso='stale1')
        check(completed['state'] == 'COMPLETED', 'stale group does not stop later batch groups')
        items = check_items(owner, 'staleAndFresh', {'stale1': 'SKIPPED',
                              'stale2': 'SKIPPED', 'freshGroup': 'CREATED'})
        stale_items = [item for item in items if any(qso['qsoId'] in {
            SAVED['qsos']['stale1']['qsoId'], SAVED['qsos']['stale2']['qsoId']}
            for qso in item['qsos'])]
        check(len(stale_items) == 1 and stale_items[0]['state'] == 'SKIPPED',
              'QSO version change skips the complete planned card')
        save_task_cards(owner, 'staleAndFresh')
        SAVED['phase'] = 4
        save()

    STEP = 'stock version change pauses and resumes using current versions'
    if SAVED['phase'] < 5:
        create_qso(owner, 'versionA', 'BI1M402', 'BG4M412', '12:00')
        create_qso(owner, 'versionB', 'BI1M402', 'BG4M412', '12:01')
        create_task(owner, 'versionChange', ('versionA', 'versionB'))
        result = ensure_task(owner, 'versionChange', ('versionA', 'versionB'), change_stock=True)
        check(result['state'] == 'COMPLETED', 'task resumes after current stock versions are reviewed')
        save_task_cards(owner, 'versionChange')
        SAVED['phase'] = 5
        save()

    STEP = 'capacity shrink requires a new preview; boundary and authorization checks'
    if SAVED['phase'] < 6:
        create_qso(owner, 'shrinkA', 'BI1M402', 'BG4M413', '13:00')
        create_qso(owner, 'shrinkB', 'BI1M402', 'BG4M413', '13:01')
        create_task(owner, 'capacityShrink', ('shrinkA', 'shrinkB'))
        result = ensure_task(owner, 'capacityShrink', ('shrinkA', 'shrinkB'), shrink=True)
        check(result['state'] == 'PAUSED', 'capacity shrink leaves the uncreated original group paused')

        call('POST', task_path(), {'requestId': request_id('limit5001'),
            'batchId': SAVED['batch']['batchId'], 'scope': 'SELECTED',
            'qsoIds': [f'nonexistent-{index:04d}' for index in range(5001)]},
            owner, (400,), 'selection over 5000 is rejected')
        call('POST', task_path(), {'requestId': request_id('foreignQso'),
            'batchId': SAVED['batch']['batchId'], 'scope': 'SELECTED',
            'qsoIds': [SAVED['foreignQsoId']]}, owner, (404,),
            'foreign-instance QSO cannot be selected into this task')
        call('POST', task_path(), {'requestId': request_id('operatorDenied'),
            'batchId': SAVED['batch']['batchId'], 'scope': 'SELECTED',
            'qsoIds': [SAVED['qsos']['shrinkA']['qsoId']]}, operator, (403,),
            'ungranted operator cannot preview card build')
        call('GET', task_path(), user=operator, statuses=(403,),
             label='ungranted operator cannot read card build tasks')
        SAVED['phase'] = 6
        save()

    STEP = 'freeze completed cards and derived inventory for restart readback'
    if SAVED['phase'] < 7:
        final_batch = batch(owner)
        final_design = design(owner)
        SAVED['snapshot'] = {'design': final_design, 'batch': final_batch,
                             'taskResults': {name: task_items(owner, name) for name in
                                ('capacitySplit', 'filterAll', 'staleAndFresh', 'versionChange')},
                             'cards': {card_id: card(owner, card_id, 'freeze final M4-02 card')
                                       for card_id in sorted(SAVED['cards'])}}
        SAVED['phase'] = 7
        SAVED['complete'] = True
        save()
        check(True, 'M4-02 fixture and derived inventory frozen for ordinary-package restart')


def readback(admin, users):
    global SAVED, STEP, WRITE_ALLOWLIST
    SAVED = read(FIXTURE)
    assert SAVED.get('complete') and SAVED['base'] == BASE, \
        'complete M4-02 smoke fixture required before readback'
    WRITE_ALLOWLIST = API + '/instances/' + SAVED['instance']['callsignId']
    STEP = 'ordinary package restart readback of multi-QSO cards and inventory'
    owner = users['owner']
    check(design(owner) == SAVED['snapshot']['design'],
          'card capacity and design read back after actual restart')
    check(batch(owner) == SAVED['snapshot']['batch'],
          'derived inventory read back after actual restart')
    for name, expected in SAVED['snapshot']['taskResults'].items():
        check(task_items(owner, name) == expected,
              'per-card results read back after actual restart')
    for card_id, expected in SAVED['snapshot']['cards'].items():
        actual = card(owner, card_id, 'read back frozen M4-02 card')
        check(actual == expected, 'multi-QSO card snapshot and associations survive restart')


def main():
    global SAVED, STEP, WRITE_ALLOWLIST, FIXTURE
    sys.stdout.reconfigure(encoding='utf-8')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=('smoke', 'readback'))
    parser.add_argument('--resume', action='store_true', help='resume an incomplete smoke fixture')
    parser.add_argument('--run', default='main', help='distinct fixture; completed runs remain frozen')
    args = parser.parse_args()
    if not re.fullmatch(r'[a-z0-9-]+', args.run):
        parser.error('--run must use lowercase letters, digits or hyphens')
    if args.run != 'main':
        FIXTURE = ROOT / ('.dev/m4-02-' + args.run + '-fixture.json')
    if args.resume and args.mode != 'smoke':
        parser.error('--resume only applies to smoke')
    passed = False
    try:
        state = read(STATE)
        source = read(ROOT / '.dev/m2-03-fixture.json')
        assert state['base'] == source['base'] == BASE == 'http://127.0.0.1:8091'
        users = {'owner': source['users']['owner'], 'operator': source['users']['operator']}
        if args.mode == 'smoke':
            smoke(state['admin'], users, source, args.resume)
        else:
            readback(state['admin'], users)
        passed = True
    except Exception as error:
        if SAVED is not None and not SAVED.get('complete'):
            SAVED['failure'] = {'step': STEP, 'type': type(error).__name__, 'message': str(error)}
            save()
        print('FAIL:', args.mode, type(error).__name__, '(details remain in the private .dev fixture)', flush=True)
    finally:
        EVIDENCE.mkdir(parents=True, exist_ok=True)
        now = datetime.now(timezone.utc)
        report = {'target': 'isolated Halo 8091', 'recordedAt': now.isoformat(),
                  'mode': args.mode, 'run': args.run, 'step': STEP, 'passed': passed,
                  'checkCount': len(CHECKS),
                  'passedCheckCount': sum(item['passed'] for item in CHECKS),
                  'checks': CHECKS}
        output = EVIDENCE / f'm4-02-http-{args.mode}-{args.run}.json'
        if output.exists():
            output = output.with_name(output.stem + '-' + now.strftime('%Y%m%dT%H%M%S%fZ') + '.json')
        write_json(output, report)
    if not passed:
        raise SystemExit(1)


if __name__ == '__main__':
    main()
