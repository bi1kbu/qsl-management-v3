"""M3-03 source matching, review, and QSO fill checks on isolated Halo 8091.

Run smoke only after deploying the M3-03 package. Credentials and full snapshots
remain in ignored .dev; checked-in evidence records assertion labels and statuses.
Use readback after an actual Halo restart. This script never deploys or restarts.
"""

import argparse
from datetime import datetime, timezone
import json
import sys
import time
from urllib.parse import urlencode
import uuid

from m0_smoke import API, BASE, ROOT, STATE, request
from m1_01_smoke import write_json


SOURCE = ROOT / '.dev/m2-03-fixture.json'
FIXTURE = ROOT / '.dev/m3-03-fixture.json'
UI_MERGE = ROOT / '.dev/m3-03-ui-merge-fixture.json'
CHECKS = []
STEP = 'start'
LAST_HTTP_FAILURE = None
EDIT_FIELDS = ('qsoDate timeOn stationCallsign call mode band freq myCity myGridsquare qth '
               'address gridsquare callSubject myRig myAntenna myFeedline txPwr rig antenna '
               'feedline rxPwr').split()


def read(path):
    return json.loads(path.read_text(encoding='utf-8'))


def key():
    return str(uuid.uuid4())


def check(condition, label):
    CHECKS.append({'check': label, 'passed': bool(condition)})
    assert condition, label
    print('PASS:', label, flush=True)


def call(method, path, body=None, user=None, statuses=(200,), label='controlled HTTP',
         content_type='application/json'):
    global LAST_HTTP_FAILURE
    status, value = request(method, path, body, user=user, content_type=content_type)
    CHECKS.append({'check': label, 'status': status, 'passed': status in statuses})
    if status not in statuses:
        LAST_HTTP_FAILURE = {'label': label, 'status': status,
                             'message': value.get('message') if isinstance(value, dict)
                             else str(value)[:500]}
    assert status in statuses, f'{label}: expected {statuses}, got {status}'
    return value


def field(name, value, field_type=None):
    encoded = str(value).encode('utf-8')
    suffix = ':' + field_type if field_type else ''
    return f'<{name}:{len(encoded)}{suffix}>'.encode('ascii') + encoded


def adi(rows, header=b''):
    return header + b''.join(b''.join(field(name, value) for name, value in row) + b'<EOR>' for row in rows)


def row(*extra):
    return [('CALL', 'BG4M303'), ('QSO_DATE', '20261023'), ('TIME_ON', '1012'),
            ('STATION_CALLSIGN', 'BI1M303'), ('MODE', 'FT8'), *extra]


def multipart(raw, filename):
    boundary = 'm303-' + uuid.uuid4().hex
    lead = (f'--{boundary}\r\nContent-Disposition: form-data; name="format"\r\n\r\nADI\r\n'
            f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{filename}"\r\n'
            'Content-Type: application/octet-stream\r\n\r\n').encode('ascii')
    return lead + raw + f'\r\n--{boundary}--\r\n'.encode('ascii'), 'multipart/form-data; boundary=' + boundary


def base(instance_id):
    return API + '/instances/' + instance_id


def imports(instance_id):
    return base(instance_id) + '/imports'


def fills(instance_id):
    return base(instance_id) + '/qso-fills'


def upload(owner, instance_id, raw, label):
    body, content_type = multipart(raw, 'm303-' + label + '.adi')
    return call('POST', imports(instance_id), body, owner, (200, 201),
                'upload ' + label, content_type)


def preview(owner, instance_id, batch, label):
    return call('GET', imports(instance_id) + '/' + batch['id'] + '/preview?'
                + urlencode({'format': 'ADI', 'page': 1, 'size': 100}), user=owner,
                label='preview ' + label)


def confirm(owner, instance_id, batch, label, library='Main log', id_field='APP_M303_ID',
            statuses=(200,)):
    body = {'version': batch['version'], 'format': 'ADI', 'activityId': None,
            'sourceLabel': 'M3-03 smoke', 'acknowledgeMissingIdentity': False,
            'sourceLibrary': library, 'sourceIdField': id_field}
    return call('POST', imports(instance_id) + '/' + batch['id'] + '/confirm', body,
                owner, statuses, 'confirm ' + label)


def wait_task(owner, path, label, timeout=55):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        status, task = request('GET', path, user=owner)
        assert status == 200, f'{label} polling returned {status}'
        if task['state'] == 'COMPLETED':
            check(True, label + ' completed')
            return task
        assert task['state'] not in ('PAUSED', 'DRAFT'), f'{label} entered {task["state"]}'
        time.sleep(1)
    raise AssertionError(f'{label} did not complete within {timeout} seconds')


def entries(owner, instance_id, batch_id, label):
    return call('GET', imports(instance_id) + '/' + batch_id + '/entries?page=1&size=100',
                user=owner, label='entries ' + label)['items']


def review(owner, instance_id, batch_id, number, label, target_id=None):
    path = imports(instance_id) + '/' + batch_id + '/entries/' + str(number) + '/review'
    if target_id:
        path += '?' + urlencode({'targetId': target_id})
    return call('GET', path, user=owner, label='review ' + label)


def resolve(owner, instance_id, batch_id, number, version, action, label, **options):
    body = {'version': version, 'action': action, 'targetId': options.get('targetId'),
            'targetVersion': options.get('targetVersion'),
            'fieldChoices': options.get('fieldChoices', {}),
            'retainedChoices': options.get('retainedChoices', {}),
            'confirmFrequencyConflict': False}
    return call('POST', imports(instance_id) + '/' + batch_id + '/entries/' + str(number) + '/resolve',
                body, owner, options.get('statuses', (200,)), 'resolve ' + label)


def qso(owner, instance_id, qso_id, label):
    return call('GET', base(instance_id) + '/qsos/' + qso_id, user=owner, label='QSO ' + label)


def fill_preview(owner, instance_id, scope, fields, label):
    return call('POST', fills(instance_id), {'requestId': key(), 'scope': scope, 'fields': fields,
                'evidence': 'M3-03 controlled source notes', 'confirmFrequencyConflict': False},
                owner, label='fill preview ' + label)


def fill_items(owner, instance_id, task_id, label):
    return call('GET', fills(instance_id) + '/' + task_id + '/items?page=1&size=100',
                user=owner, label='fill items ' + label)['items']


def fill_confirm(owner, instance_id, task, label):
    path = fills(instance_id) + '/' + task['id']
    call('POST', path + '/confirm', {'version': task['version']}, owner, label='fill confirm ' + label)
    return wait_task(owner, path, 'fill ' + label)


def full_qso_snapshot(owner, instance_id, qso_ids):
    return {name: qso(owner, instance_id, qso_id, 'snapshot ' + name)
            for name, qso_id in qso_ids.items()}


def smoke(admin, source):
    global STEP
    owner = source['users']['owner']
    viewer = source['users']['viewer']
    operator = source['users']['operator']
    assert BASE in ('http://127.0.0.1:8091', 'http://127.0.0.1:8092')
    if BASE.endswith(':8092'):
        from m6_05_lifecycle import target
        target()
    saved = read(FIXTURE) if FIXTURE.exists() else None
    if saved is not None and not saved['complete'] and set(saved['fills']) == {'batch', 'activity', 'selected'} \
        and {'primary', 'manualNew', 'anchor'}.issubset(saved['qsos']):
        return finish_smoke(source, saved)
    resume_noid = saved is not None and not saved['complete'] and set(saved['batches']) == {'first', 'second', 'noid'} \
        and set(saved['qsos']) == {'primary'} and 'cardSnapshot' in saved
    resume_repeat = saved is not None and not saved['complete'] and set(saved['batches']) == {'first'} \
        and set(saved['qsos']) == {'primary'} and 'cardSnapshot' in saved
    if resume_noid:
        fixture = saved
        iid, oid = fixture['instanceId'], fixture['otherInstanceId']
        primary_id = fixture['qsos']['primary']
        card = fixture['cardSnapshot']
        batch1 = call('GET', imports(iid) + '/' + fixture['batches']['first'], user=owner,
                      label='reuse completed first batch')
        repeat_row = row(('APP_M303_ID', ' ID-01 '), ('APP_M303_COLOR', 'blue'),
                         ('APP_M303_NOTE', 'later'), ('QTH', 'Park'))
        repeat_raw = adi([repeat_row], header=b'Generated by M303 '
                         + field('PROGRAMID', 'M303') + b'<EOH>')
        repeated = upload(owner, iid, repeat_raw, 'repeat-existing')
        conflict_row = row(('APP_M303_ID', ' ID-01 '), ('APP_M303_COLOR', 'green'),
                           ('APP_M303_NOTE', 'later'), ('QTH', 'Source site'))
        conflict_saved = upload(owner, iid, adi([conflict_row]), 'conflict-existing')
        check(repeated['state'] == conflict_saved['state'] == 'COMPLETED',
              'resume reuses completed duplicate and conflict batches')
        fixture['batches'].update(repeat=repeated['id'], conflict=conflict_saved['id'])
        write_json(FIXTURE, fixture)
    elif resume_repeat:
        fixture = saved
        iid, oid = fixture['instanceId'], fixture['otherInstanceId']
        primary_id = fixture['qsos']['primary']
        card = fixture['cardSnapshot']
        batch1 = call('GET', imports(iid) + '/' + fixture['batches']['first'], user=owner,
                      label='reuse completed first batch')
        second_row = row(('APP_M303_ID', ' ID-01 '), ('APP_M303_COLOR', 'blue'),
                         ('APP_M303_NOTE', 'later'), ('QTH', 'Park'))
        second = upload(owner, iid, adi([second_row]), 'second-existing')
        check(second['state'] == 'COMPLETED', 'resume reuses completed second source batch')
        fixture['batches']['second'] = second['id']
        write_json(FIXTURE, fixture)
        manual = qso(owner, iid, primary_id, 'saved manual edit')
        check(manual['qth'] == 'Manual site', 'resume uses previously edited source-bound QSO')
    else:
        STEP = 'create dedicated instances'
        if FIXTURE.exists():
            fixture = read(FIXTURE)
            assert fixture['base'] == BASE and not fixture['complete'] and not fixture['batches'] \
                and not fixture['fills'] and not fixture['qsos'], \
                'Only the initial pre-import M3-03 partial fixture can resume automatically'
            iid, oid = fixture['instanceId'], fixture['otherInstanceId']
            check(call('GET', base(iid), user=owner, label='reuse initial instance')['callsignId'] == iid
                  and call('GET', base(oid), user=owner, label='reuse isolation instance')['callsignId'] == oid,
                  'initial failed run reuses its two isolated instances')
        else:
            first = call('POST', API + '/instances', {'requestId': key(), 'callsign': 'BI1M303'},
                         owner, (201,), 'create M3-03 instance')
            other = call('POST', API + '/instances', {'requestId': key(), 'callsign': 'BI1M303'},
                         owner, (201,), 'create isolation instance')
            iid, oid = first['callsignId'], other['callsignId']
            fixture = {'base': BASE, 'instanceId': iid, 'otherInstanceId': oid,
                       'activityId': first['defaultActivity']['activityId'], 'batches': {},
                       'fills': {}, 'qsos': {}, 'complete': False}
            write_json(FIXTURE, fixture)

        STEP = 'source ID first import'
        first_row = row(('APP_M303_ID', ' ID-01 '), ('APP_M303_COLOR', 'blue'))
        batch1 = upload(owner, iid, adi([first_row]), 'first')
        fixture['batches']['first'] = batch1['id']
        write_json(FIXTURE, fixture)
        prior = preview(owner, iid, batch1, 'first')
        check(prior['total'] == 1 and prior['issues'] == []
              and {'APP_M303_ID', 'APP_M303_COLOR'}.issubset(prior['sourceFieldNames']),
              'preview exposes canonical source-ID candidates from all rows')
        confirm(owner, iid, batch1, 'first')
        done1 = wait_task(owner, imports(iid) + '/' + batch1['id'], 'first import')
        e1 = entries(owner, iid, batch1['id'], 'first')[0]
        check(done1['counts'].get('IMPORTED') == 1 and e1['state'] == 'IMPORTED'
              and e1['sourceIdentity'] == {'library': 'Main log', 'field': 'APP_M303_ID', 'recordId': ' ID-01 '},
              'source identity is persisted on imported row')
        primary_id = e1['qsoId']
        fixture['qsos']['primary'] = primary_id
        first_qso = qso(owner, iid, primary_id, 'first import')
        check(first_qso['qth'] is None and first_qso['myCity'] is None,
              'missing imported facts remain empty')

        STEP = 'card snapshot before source merge'
        design = call('POST', base(iid) + '/carddesigns', {'requestId': key(), 'name': 'M3-03 snapshot'},
                      owner, (201,), 'create card design')
        stock = call('POST', base(iid) + '/cardbatches', {'requestId': key(),
                     'cardDesignId': design['cardDesignId'], 'name': 'M3-03 card stock',
                     'totalQuantity': 2, 'initialAvailable': 2}, owner, (201,), 'create card stock')
        card = call('POST', base(iid) + '/cards', {'requestId': key(), 'batchId': stock['batchId'],
                    'qsoIds': [primary_id]}, owner, (201,), 'create snapshot card')
        fixture['cardId'] = card['cardId']
        fixture['cardSnapshot'] = card
        write_json(FIXTURE, fixture)

        STEP = 'same source newer version automatically fills and retains'
        second_row = row(('APP_M303_ID', ' ID-01 '), ('APP_M303_COLOR', 'blue'),
                         ('APP_M303_NOTE', 'later'), ('QTH', 'Park'))
        batch2 = upload(owner, iid, adi([second_row]), 'second')
        fixture['batches']['second'] = batch2['id']
        confirm(owner, iid, batch2, 'second')
        done2 = wait_task(owner, imports(iid) + '/' + batch2['id'], 'second import')
        e2 = entries(owner, iid, batch2['id'], 'second')[0]
        merged = qso(owner, iid, primary_id, 'automatically merged')
        sources = call('GET', base(iid) + '/qsos/' + primary_id + '/sources', user=owner,
                       label='read merged source values')
        retained = {value['field']['name']: value['field']['value'] for value in sources['retainedValues']}
        check(done2['counts'].get('MERGED') == 1 and e2['qsoId'] == primary_id
              and merged['qth'] == 'Park' and retained.get('APP_M303_COLOR') == 'blue'
              and retained.get('APP_M303_NOTE') == 'later' and len(sources['origins']) == 2,
              'bound new source version fills QSO and unions retained ADIF values')
        check(call('GET', base(iid) + '/cards/' + card['cardId'], user=owner,
                   label='card after automatic merge') == card,
              'card snapshot does not follow QSO merge')

        STEP = 'exact source version after manual edit'
        edit = {name: merged.get(name) for name in EDIT_FIELDS}
        edit.update({'version': merged['version'], 'qth': 'Manual site', 'details': merged.get('details')})
        edit['confirmIncomplete'] = True
        manual = call('PUT', base(iid) + '/qsos/' + primary_id, edit, owner,
                      label='manually edit imported QSO')
    if not resume_noid:
        third_raw = adi([second_row], header=b'Generated by M303 ' + field('PROGRAMID', 'M303') + b'<EOH>')
        batch3 = upload(owner, iid, third_raw, 'repeat')
        fixture['batches']['repeat'] = batch3['id']
        confirm(owner, iid, batch3, 'repeat')
        done3 = wait_task(owner, imports(iid) + '/' + batch3['id'], 'repeat import')
        e3 = entries(owner, iid, batch3['id'], 'repeat')[0]
        after_repeat = qso(owner, iid, primary_id, 'repeat')
        check(done3['counts'].get('DUPLICATE') == 1 and e3['state'] == 'DUPLICATE'
              and after_repeat['qth'] == 'Manual site' and after_repeat['version'] >= manual['version'],
              'exact source version does not overwrite later manual edit')

        STEP = 'conflicting bound version requires explicit field and retained choices'
        conflict_row = row(('APP_M303_ID', ' ID-01 '), ('APP_M303_COLOR', 'green'),
                           ('APP_M303_NOTE', 'later'), ('QTH', 'Source site'))
        conflict_batch = upload(owner, iid, adi([conflict_row]), 'conflict')
        fixture['batches']['conflict'] = conflict_batch['id']
        confirm(owner, iid, conflict_batch, 'conflict')
        wait_task(owner, imports(iid) + '/' + conflict_batch['id'], 'conflict import')
        conflict_entry = entries(owner, iid, conflict_batch['id'], 'conflict')[0]
        review_data = review(owner, iid, conflict_batch['id'], 1, 'bound conflict')
        field_conflicts = {diff['field'] for diff in review_data['preview']['fields']
                           if diff['kind'] == 'CONFLICT'}
        retained_conflicts = {diff['name'] for diff in review_data['preview']['retained']
                              if diff['kind'] == 'CONFLICT'}
        check(conflict_entry['state'] == 'REVIEW' and review_data['bound']
              and 'qth' in field_conflicts and 'APP_M303_COLOR' in retained_conflicts,
              'field and retained conflicts are explicit in bound review')
        target_version = review_data['preview']['qso']['version']
        incomplete = resolve(owner, iid, conflict_batch['id'], 1, review_data['version'], 'MERGE',
                             'incomplete conflict choices', targetId=primary_id,
                             targetVersion=target_version)
        check(incomplete['state'] == 'REVIEW' and incomplete['error'],
              'missing conflict choices return row to review without writing QSO')
        review_data = review(owner, iid, conflict_batch['id'], 1, 'after rejected choices')
        resolved = resolve(owner, iid, conflict_batch['id'], 1, review_data['version'], 'MERGE',
                           'explicit conflict choices', targetId=primary_id,
                           targetVersion=review_data['preview']['qso']['version'],
                           fieldChoices={'qth': 'EXISTING'},
                           retainedChoices={'APP_M303_COLOR': 'INCOMING'})
        sources = call('GET', base(iid) + '/qsos/' + primary_id + '/sources', user=owner,
                       label='read explicitly merged retained values')
        retained = {value['field']['name']: value['field']['value'] for value in sources['retainedValues']}
        check(resolved['state'] == 'MERGED' and qso(owner, iid, primary_id, 'choice result')['qth'] == 'Manual site'
              and retained.get('APP_M303_COLOR') == 'green' and retained.get('APP_M303_NOTE') == 'later',
              'EXISTING QSO fact and INCOMING retained value are resolved independently')

    STEP = 'no-ID rows are reviewed as ordinary candidates'
    # The fourth row makes APP_M303_ID a selectable field; the first three omit it.
    noid_rows = [row(('COMMENT', 'manual new')),
                 row(('MY_RIG', 'IC-705')),
                 row(('COMMENT', 'manual skip')),
                 [('CALL', 'BG4ANCH'), ('QSO_DATE', '20261023'), ('TIME_ON', '1100'),
                  ('STATION_CALLSIGN', 'BI1M303'), ('MODE', 'FT8'),
                  ('APP_M303_ID', 'ANCHOR')]]
    if resume_noid:
        noid_batch = call('GET', imports(iid) + '/' + fixture['batches']['noid'],
                          user=owner, label='reuse completed no-ID batch')
        check(noid_batch['state'] == 'COMPLETED', 'resume keeps completed no-ID batch')
    else:
        noid_batch = upload(owner, iid, adi(noid_rows), 'noid')
        fixture['batches']['noid'] = noid_batch['id']
        noid_page = call('GET', imports(iid) + '/' + noid_batch['id']
                         + '/preview?format=ADI&page=1&size=1', user=owner,
                         label='preview first no-ID page')
        check(noid_page['total'] == 4 and 'APP_M303_ID' in noid_page['sourceFieldNames'],
              'source field choices include later rows beyond current preview page')
        confirm(owner, iid, noid_batch, 'noid')
        wait_task(owner, imports(iid) + '/' + noid_batch['id'], 'no-ID import')
    noid_entries = entries(owner, iid, noid_batch['id'], 'noid')
    check(len(noid_entries) == 4 and all(entry['state'] == 'REVIEW'
          and entry.get('sourceIdentity') is None for entry in noid_entries[:3])
          and noid_entries[3]['state'] == 'IMPORTED',
          'blank source IDs use ordinary candidate review without binding')
    fixture['qsos']['anchor'] = noid_entries[3]['qsoId']
    new_review = review(owner, iid, noid_batch['id'], 1, 'no-ID NEW')
    check(new_review['candidates']['total'] >= 1, 'no-ID review lists similar QSO candidates')
    new_entry = resolve(owner, iid, noid_batch['id'], 1, new_review['version'], 'NEW', 'no-ID NEW')
    check(new_entry['state'] == 'IMPORTED' and new_entry['qsoId'] != primary_id,
          'explicit NEW creates separate QSO despite similarity')
    fixture['qsos']['manualNew'] = new_entry['qsoId']
    merge_review = review(owner, iid, noid_batch['id'], 2, 'no-ID MERGE', primary_id)
    merge_entry = resolve(owner, iid, noid_batch['id'], 2, merge_review['version'], 'MERGE',
                          'no-ID MERGE', targetId=primary_id,
                          targetVersion=merge_review['preview']['qso']['version'])
    check(merge_entry['state'] == 'MERGED' and qso(owner, iid, primary_id, 'no-ID merge')['myRig'] == 'IC-705',
          'explicit no-ID MERGE fills selected target')
    skip_review = review(owner, iid, noid_batch['id'], 3, 'no-ID SKIP')
    skip_entry = resolve(owner, iid, noid_batch['id'], 3, skip_review['version'], 'SKIP', 'no-ID SKIP')
    check(skip_entry['state'] == 'SKIPPED' and skip_entry.get('qsoId') is None,
          'explicit no-ID SKIP persists without QSO mutation')

    STEP = 'duplicate selected source IDs reject whole confirmation'
    duplicate = upload(owner, iid, adi([row(('APP_M303_ID', 'same')),
                                        row(('APP_M303_ID', 'same'))]), 'duplicate-id')
    fixture['batches']['duplicateId'] = duplicate['id']
    confirm(owner, iid, duplicate, 'duplicate IDs', statuses=(400,))
    check(call('GET', imports(iid) + '/' + duplicate['id'], user=owner,
               label='duplicate-ID draft remains')['state'] == 'DRAFT',
          'duplicate source IDs leave batch unconfirmed')

    STEP = 'batch, activity and selected fill scopes'
    batch_task = fill_preview(owner, iid, {'kind': 'IMPORT_BATCH', 'batchId': batch1['id']},
                              {'myCity': 'Batch city'}, 'source batch')
    fixture['fills']['batch'] = batch_task['id']
    batch_items = fill_items(owner, iid, batch_task['id'], 'source batch')
    check(batch_task['state'] == 'DRAFT' and batch_task['total'] == 1
          and [item['qsoId'] for item in batch_items] == [primary_id]
          and batch_items[0]['state'] == 'READY',
          'import-batch scope includes original QSO through source index')
    fill_confirm(owner, iid, batch_task, 'source batch')
    check(qso(owner, iid, primary_id, 'batch fill')['myCity'] == 'Batch city',
          'batch fill adds only empty field')
    activity_task = fill_preview(owner, iid, {'kind': 'ACTIVITY', 'activityId': fixture['activityId']},
                                 {'myAntenna': 'EFHW'}, 'activity')
    fixture['fills']['activity'] = activity_task['id']
    activity_items = fill_items(owner, iid, activity_task['id'], 'activity')
    check(activity_task['total'] >= 2 and {primary_id, new_entry['qsoId']}.issubset(
          {item['qsoId'] for item in activity_items}),
          'activity scope freezes matching target IDs in preview')
    fill_confirm(owner, iid, activity_task, 'activity')
    check(qso(owner, iid, primary_id, 'activity fill')['myAntenna'] == 'EFHW'
          and qso(owner, iid, new_entry['qsoId'], 'activity fill new')['myAntenna'] == 'EFHW',
          'activity fill handles all its current QSO targets')
    selected_task = fill_preview(owner, iid, {'kind': 'SELECTED',
                                 'qsoIds': [primary_id, primary_id, new_entry['qsoId']]},
                                 {'myCity': 'Selected city'}, 'selected')
    fixture['fills']['selected'] = selected_task['id']
    selected_items = fill_items(owner, iid, selected_task['id'], 'selected')
    check(selected_task['total'] == 2 and len(selected_items) == 2,
          'selected scope deduplicates QSO IDs')
    fill_confirm(owner, iid, selected_task, 'selected')
    check(qso(owner, iid, primary_id, 'selected preserved')['myCity'] == 'Batch city'
          and qso(owner, iid, new_entry['qsoId'], 'selected filled')['myCity'] == 'Selected city',
          'selected fill preserves occupied value and fills the other target')
    check(call('GET', base(iid) + '/cards/' + card['cardId'], user=owner,
               label='card after all fills') == card,
          'card snapshot remains independent of import and bulk fill')

    finish_smoke(source, fixture)


def finish_smoke(source, fixture):
    global STEP
    owner = source['users']['owner']
    operator = source['users']['operator']
    viewer = source['users']['viewer']
    iid, oid = fixture['instanceId'], fixture['otherInstanceId']
    primary_id = fixture['qsos']['primary']
    card = fixture['cardSnapshot']
    batch1 = {'id': fixture['batches']['first']}
    batch_task = {'id': fixture['fills']['batch']}
    STEP = 'cross-instance and role boundaries'
    if 'foreign' in fixture['qsos']:
        foreign = qso(owner, oid, fixture['qsos']['foreign'], 'saved foreign-instance QSO')
    else:
        matches = call('GET', base(oid) + '/qsos?call=BG4OTHER&page=1&size=20',
                       user=owner, label='check uncertain foreign-instance write')
        assert matches['total'] <= 1, 'foreign-instance check found more than one QSO'
        foreign = matches['items'][0] if matches['total'] == 1 else call(
            'POST', base(oid) + '/qsos', {'requestId': key(), 'qsoDate': '2026-10-23',
            'timeOn': '12:00', 'stationCallsign': 'BI1M303', 'call': 'BG4OTHER',
            'mode': 'FT8', 'band': '20m', 'myCity': 'Other instance',
            'qth': 'Other QTH'}, owner, (201,), 'create foreign-instance QSO')
        check(foreign['callsignId'] == oid and foreign['call'] == 'BG4OTHER'
              and foreign['myCity'] == 'Other instance',
              'uncertain foreign QSO is identified before reuse')
        fixture['qsos']['foreign'] = foreign['qsoId']
        write_json(FIXTURE, fixture)
    call('POST', fills(iid), {'requestId': key(), 'scope': {'kind': 'SELECTED',
         'qsoIds': [primary_id, foreign['qsoId']]}, 'fields': {'rig': 'Denied'},
         'evidence': 'M3-03 isolated scope'}, owner, (404,), 'reject cross-instance fill target')
    call('GET', imports(oid) + '/' + batch1['id'], user=owner, statuses=(404,),
         label='reject cross-instance import batch read')
    call('GET', fills(oid) + '/' + batch_task['id'], user=owner, statuses=(404,),
         label='reject cross-instance fill task read')
    call('GET', fills(iid) + '/' + batch_task['id'], user=operator, statuses=(403,),
         label='unshared operator cannot inspect fill task')
    call('POST', fills(iid), {'requestId': key(), 'scope': {'kind': 'SELECTED',
         'qsoIds': [primary_id]}, 'fields': {'rig': 'Denied'},
         'evidence': 'Unshared forbidden'}, operator, (403,), 'unshared operator cannot preview write')
    call('GET', imports(iid) + '/' + batch1['id'] + '/entries/1/review',
         user=operator, statuses=(403,), label='unshared operator cannot open write review')
    call('GET', fills(iid) + '/' + batch_task['id'], user=viewer, statuses=(403,),
         label='unshared visitor cannot inspect fill task')
    call('GET', fills(iid) + '/' + batch_task['id'], statuses=(401, 403),
         label='anonymous caller cannot inspect task')

    STEP = 'deleted binding remains bound and can only be skipped'
    current = qso(owner, iid, primary_id, 'before source-bound deletion')
    deleted = call('POST', base(iid) + '/qsos/' + primary_id + '/soft-delete',
                   {'version': current['version']}, owner, label='soft-delete bound QSO')
    deleted_batch = upload(owner, iid, adi([row(('APP_M303_ID', ' ID-01 '),
                               ('APP_M303_COLOR', 'red'))]), 'deleted-binding')
    fixture['batches']['deletedBinding'] = deleted_batch['id']
    confirm(owner, iid, deleted_batch, 'deleted binding')
    wait_task(owner, imports(iid) + '/' + deleted_batch['id'], 'deleted binding')
    deleted_review = review(owner, iid, deleted_batch['id'], 1, 'deleted binding')
    check(deleted_review['bound'] and deleted_review['deletedTarget']
          and deleted_review['state'] == 'REVIEW',
          'soft-deleted source target retains binding and requires review')
    resolve(owner, iid, deleted_batch['id'], 1, deleted_review['version'], 'NEW',
            'deleted binding NEW denied', statuses=(409,))
    deleted_review = review(owner, iid, deleted_batch['id'], 1, 'deleted binding after denial')
    skipped = resolve(owner, iid, deleted_batch['id'], 1, deleted_review['version'], 'SKIP',
                      'deleted binding SKIP')
    check(skipped['state'] == 'SKIPPED' and qso(owner, iid, primary_id, 'deleted bound result')['version']
          == deleted['version'], 'deleted binding cannot create another QSO or mutate old one')

    STEP = 'save private readback snapshot'
    fixture['snapshot'] = {'qsos': full_qso_snapshot(owner, iid,
                           {name: qid for name, qid in fixture['qsos'].items() if name != 'foreign'}),
                           'sources': call('GET', base(iid) + '/qsos/' + primary_id + '/sources',
                                           user=owner, label='snapshot merged sources'),
                           'card': call('GET', base(iid) + '/cards/' + card['cardId'], user=owner,
                                        label='snapshot card'),
                           'batches': {name: {'batch': call('GET', imports(iid) + '/' + bid,
                                       user=owner, label='snapshot batch ' + name),
                                       'entries': entries(owner, iid, bid, 'snapshot ' + name)}
                                       for name, bid in fixture['batches'].items()},
                           'fills': {name: {'task': call('GET', fills(iid) + '/' + fid,
                                     user=owner, label='snapshot fill ' + name),
                                     'items': fill_items(owner, iid, fid, 'snapshot ' + name)}
                                     for name, fid in fixture['fills'].items()}}
    fixture['complete'] = True
    write_json(FIXTURE, fixture)
    check(True, 'private complete snapshot saved for actual restart readback')


def readback(admin, source):
    global STEP
    STEP = 'read persisted M3-03 state after actual restart'
    fixture = read(FIXTURE)
    assert fixture['complete'] and fixture['base'] == BASE
    owner = source['users']['owner']
    iid = fixture['instanceId']
    expected = fixture['snapshot']
    actual_qsos = full_qso_snapshot(owner, iid,
                   {name: qid for name, qid in fixture['qsos'].items() if name != 'foreign'})
    check(actual_qsos == expected['qsos'], 'QSO fields, source binding and deleted state survive restart')
    actual_sources = call('GET', base(iid) + '/qsos/' + fixture['qsos']['primary'] + '/sources',
                          user=owner, label='readback merged sources')
    check(actual_sources == expected['sources'], 'source identities, origins and retained values survive restart')
    actual_card = call('GET', base(iid) + '/cards/' + fixture['cardId'], user=owner,
                       label='readback card')
    check(actual_card == expected['card'], 'independent Card snapshot survives restart')
    for name, bid in fixture['batches'].items():
        batch = call('GET', imports(iid) + '/' + bid, user=owner, label='readback batch ' + name)
        rows = entries(owner, iid, bid, 'readback ' + name)
        check({'batch': batch, 'entries': rows} == expected['batches'][name],
              'import batch and row outcomes survive restart: ' + name)
    for name, fid in fixture['fills'].items():
        task = call('GET', fills(iid) + '/' + fid, user=owner, label='readback fill ' + name)
        rows = fill_items(owner, iid, fid, 'readback ' + name)
        check({'task': task, 'items': rows} == expected['fills'][name],
              'fill scope and per-QSO receipts survive restart: ' + name)


def ui_merge(admin, source):
    global STEP
    STEP = 'prepare one unresolved ordinary-QSO merge for desktop review'
    owner = source['users']['owner']
    fixture = read(FIXTURE)
    assert fixture['complete'] and fixture['base'] == BASE
    iid, target_id = fixture['otherInstanceId'], fixture['qsos']['foreign']
    target = qso(owner, iid, target_id, 'UI merge target')
    if target['auditPending'] or target['referencePending']:
        target = call('POST', base(iid) + '/qsos/' + target_id + '/resume-reference',
                      user=owner, label='finish uncertain ordinary QSO audit and reference')
        check(not target['auditPending'] and not target['referencePending'],
              'ordinary QSO is ready for merge review')
    if UI_MERGE.exists():
        saved = read(UI_MERGE)
        assert saved['instanceId'] == iid and saved['targetId'] == target_id
        batch = call('GET', imports(iid) + '/' + saved['batchId'], user=owner,
                     label='reuse UI merge batch')
    else:
        raw = adi([[('CALL', target['call']), ('QSO_DATE', target['qsoDate'].replace('-', '')),
                    ('TIME_ON', target['timeOn'].replace(':', '')),
                    ('STATION_CALLSIGN', target['stationCallsign']), ('MODE', target['mode']),
                    ('BAND', target['band']), ('MY_CITY', target['myCity']),
                    ('QTH', 'UI imported QTH')]])
        batch = upload(owner, iid, raw, 'ui-merge-review')
        if batch['state'] == 'DRAFT':
            confirm(owner, iid, batch, 'UI merge review', library=None, id_field=None)
            batch = wait_task(owner, imports(iid) + '/' + batch['id'], 'UI merge review')
    row_entry = entries(owner, iid, batch['id'], 'UI merge review')[0]
    candidate = review(owner, iid, batch['id'], 1, 'UI merge review', target_id)
    conflicts = {diff['field'] for diff in candidate['preview']['fields']
                 if diff['kind'] == 'CONFLICT'}
    check(batch['state'] == 'COMPLETED' and row_entry['state'] == 'REVIEW'
          and not row_entry.get('decisionPending') and row_entry.get('sourceIdentity') is None
          and candidate['candidates']['total'] >= 1 and conflicts == {'qth'},
          'UI fixture waits for explicit merge with only QTH conflict')
    result = {'base': BASE, 'instanceId': iid, 'batchId': batch['id'],
              'entryNumber': 1, 'targetId': target_id}
    write_json(UI_MERGE, result)
    check(True, 'UI merge fixture saved privately outside frozen readback snapshot')


def main():
    sys.stdout.reconfigure(encoding='utf-8')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=('smoke', 'readback', 'restart', 'ui-merge'))
    args = parser.parse_args()
    mode = {'restart': 'readback', 'ui-merge': 'ui_merge'}.get(args.mode, args.mode)
    passed = False
    try:
        state, source = read(STATE), read(SOURCE)
        assert state['base'] == source['base'] == BASE == 'http://127.0.0.1:8091'
        globals()[mode](state['admin'], source)
        passed = True
    except Exception as error:
        write_json(ROOT / '.dev/m3-03-http-error.json',
                   {'mode': args.mode, 'step': STEP, 'type': type(error).__name__,
                    'message': str(error), 'http': LAST_HTTP_FAILURE})
        print('FAIL:', args.mode, type(error).__name__, '(details in ignored .dev)', flush=True)
    finally:
        report = {'target': 'isolated Halo 8091', 'recordedAt': datetime.now(timezone.utc).isoformat(),
                  'mode': args.mode, 'passed': passed, 'checks': CHECKS}
        write_json(ROOT / f'docs/delivery/evidence/m3-03-http-{args.mode}.json', report)
    if not passed:
        raise SystemExit(1)


if __name__ == '__main__':
    main()
