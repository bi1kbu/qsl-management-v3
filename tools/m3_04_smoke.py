"""M3-04 controlled export checks; only isolated Halo 8091, existing test accounts.

Creates its own synthetic QSO fixtures. No role changes, no prior fixture edits.
Full response snapshots stay in ignored .dev; public evidence contains assertions.
"""
import argparse
from datetime import datetime, timezone
import json
import sys
import uuid
from urllib.parse import urlencode

from m0_smoke import API, BASE, ROOT, STATE, request
from m1_01_smoke import write_json

FIXTURE = ROOT / '.dev/m3-04-fixture.json'
EXPORT = ROOT / '.dev/m3-04-export'
CHECKS = []


def read(path):
    return json.loads(path.read_text(encoding='utf-8'))


def check(value, label):
    CHECKS.append({'check': label, 'passed': bool(value)})
    assert value, label
    print('PASS:', label, flush=True)


def call(method, path, user, body=None, statuses=(200,), label='controlled export HTTP'):
    status, value = request(method, path, body, user=user)
    CHECKS.append({'check': label, 'status': status, 'passed': status in statuses})
    if status not in statuses:
        message = value.get('message') if isinstance(value, dict) else str(value)[:250]
        raise AssertionError(f'{label}: {status}, {message}')
    return value


def export_request(qso_ids=None, fmt='ADI', filters=None):
    return {'scope': 'SELECTED' if qso_ids else 'FILTERED', 'qsoIds': qso_ids or [],
            'format': fmt, 'filters': filters or {'deleted': False}, 'corrections': [],
            'versions': [], 'acknowledgeOmissions': True}


def preview(user, iid, body, statuses=(200,)):
    return call('POST', API + '/instances/' + iid + '/exports/preview', user, body,
                statuses, 'preview ' + body['format'])


def download(user, iid, body, shown, statuses=(200,)):
    return call('POST', API + '/instances/' + iid + '/exports/download', user,
                {**body, 'versions': shown['versions']}, statuses, 'download ' + body['format'])


def fixture(owner):
    if FIXTURE.exists():
        saved = read(FIXTURE)
        assert saved['base'] == BASE
    else:
        first = call('POST', API + '/instances', owner,
                     {'requestId': str(uuid.uuid4()), 'callsign': 'BI1M304'}, (201,), 'create export fixture')
        other = call('POST', API + '/instances', owner,
                     {'requestId': str(uuid.uuid4()), 'callsign': 'BI1M304'}, (201,), 'create isolation fixture')
        saved = {'base': BASE, 'instanceId': first['callsignId'],
                 'otherInstanceId': other['callsignId'], 'activityId': first['defaultActivity']['activityId'],
                 'qsos': [], 'complete': False}
        write_json(FIXTURE, saved)
    base = API + '/instances/' + saved['instanceId']
    for i in range(len(saved['qsos']), 22):
        body = {'requestId': str(uuid.uuid4()), 'activityId': saved['activityId'],
                'qsoDate': '2026-10-23', 'timeOn': f'12:{i:02d}',
                'stationCallsign': 'BI1M304', 'call': 'BG4M304', 'mode': 'SSB',
                'freq': '14.25', 'band': '20m', 'myCity': 'Beijing', 'qth': '北京 Park',
                'details': {'comment': '中文与 ASCII 123'}}
        if i == 21:
            body['details']['qthIntl'] = '天津'
        qso = call('POST', base + '/qsos', owner, body, (201,), 'create synthetic QSO')
        saved['qsos'].append(qso)
        write_json(FIXTURE, saved)
    return saved


def smoke(admin, users):
    owner = users['owner']
    f = fixture(owner)
    iid = f['instanceId']
    base = API + '/instances/' + iid
    first = f['qsos'][0]
    body = export_request([first['qsoId']])
    before = call('GET', base + '/qsos/' + first['qsoId'], owner)
    shown = preview(owner, iid, body)
    check(shown['canDownload'] and len(shown['rows']) == 1, 'owner can preview selected QSO')
    if any(x['omitted'] for x in shown['issues']):
        download(owner, iid, {**body, 'acknowledgeOmissions': False}, shown, (400,))
    adi = download(owner, iid, body, shown)
    check(adi.isascii() and 'BEIJING Park' in adi and '<TIME_ON:4>1200' in adi,
          'runtime pinyin dictionary and standard ASCII ADI preserve actual UTC facts')
    changed = {**body, 'corrections': [{'qsoId': first['qsoId'], 'fieldName': 'QTH', 'value': 'Beijing Park'}]}
    updated = preview(owner, iid, changed)
    corrected = download(owner, iid, changed, updated)
    check('<QTH:12>Beijing Park' in corrected, 'temporary ASCII correction is applied after preview')
    adx_body = export_request([first['qsoId']], 'ADX')
    adx_preview = preview(owner, iid, adx_body)
    adx = download(owner, iid, adx_body, adx_preview)
    check('<QTH_INTL>北京 Park</QTH_INTL>' in adx, 'ADX keeps Unicode in international field')
    check(call('GET', base + '/qsos/' + first['qsoId'], owner) == before,
          'preview, corrections and downloads do not change QSO facts or version')
    output = EXPORT
    output.mkdir(exist_ok=True)
    (output / 'selected.adi').write_bytes(adi.encode('ascii'))
    (output / 'selected.adx').write_bytes(adx.encode('utf-8'))

    all_body = export_request(filters={'from': '2026-10-23', 'to': '2026-10-23',
                                       'call': 'bg4m304', 'mode': 'SSB', 'deleted': False})
    all_preview = preview(owner, iid, all_body)
    check(len(all_preview['rows']) == 22, 'all filtered results include records beyond a 20-row page')
    check(download(owner, iid, {**all_body, 'acknowledgeOmissions': True}, all_preview).count('<EOR>') == 22,
          'complete filtered download is not truncated')
    conflict_body = export_request([f['qsos'][21]['qsoId']], 'ADX')
    conflict = preview(owner, iid, conflict_body)
    check(not conflict['canDownload'] and any(x['blocking'] for x in conflict['issues']),
          'different ordinary Chinese and independent international original block ADX')
    download(owner, iid, conflict_body, conflict, (400,))
    preview(owner, iid, {**conflict_body, 'corrections': [
        {'qsoId': f['qsos'][21]['qsoId'], 'fieldName': 'QTH', 'value': 'Beijing'}]}, (400,))
    preview(owner, f['otherInstanceId'], body, (404,))
    preview(users['viewer'], iid, body, (403, 404))
    preview(None, iid, body, (401, 403))
    # 5000 selected IDs plus preview versions exceed common framework default body buffers.
    large_ids = ['qso-' + str(uuid.uuid4()) for _ in range(5000)]
    large = export_request(large_ids)
    large['versions'] = [{'qsoId': x, 'version': 1234567890} for x in large_ids]
    preview(owner, iid, large, (404,))
    preview(owner, iid, export_request(large_ids + ['one-too-many']), (400,))

    # Mutate only our dedicated final ordinary record to verify version and membership rechecks.
    target = f['qsos'][20]
    target_body = export_request([target['qsoId']])
    target_preview = preview(owner, iid, target_body)
    edited = call('PUT', base + '/qsos/' + target['qsoId'], owner,
                  {'version': target['version'], 'qsoDate': target['qsoDate'], 'timeOn': target['timeOn'],
                   'stationCallsign': 'BI1M304', 'call': 'BG4M304', 'mode': 'SSB', 'freq': '14.25',
                   'band': '20m', 'myCity': 'Beijing', 'qth': 'Changed location', 'details': target['details']})
    download(owner, iid, target_body, target_preview, (409,))
    deleted = call('POST', base + '/qsos/' + target['qsoId'] + '/soft-delete', owner,
                   {'version': edited['version']})
    deleted_body = export_request([target['qsoId']], filters={'deleted': True})
    deleted_preview = preview(owner, iid, deleted_body)
    check(download(owner, iid, deleted_body, deleted_preview).count('<EOR>') == 1,
          'P02 management explicitly exports a soft-deleted QSO')
    preview(owner, iid, target_body, (404,))
    download(owner, iid, all_body, all_preview, (409,))
    audits = call('GET', base + '/audit?' + urlencode({'from': datetime.now(timezone.utc).date().isoformat(), 'to': datetime.now(timezone.utc).date().isoformat(),
                  'resource': 'QsoExport', 'page': 1, 'size': 100}), owner)
    check({'PREVIEW_QSO_EXPORT', 'DOWNLOAD_QSO_EXPORT'}.issubset(
        {item['action'] for item in audits['items']}), 'important export reads have persisted audit events')
    f.update(complete=True, firstSnapshot=before, deletedSnapshot=deleted)
    write_json(FIXTURE, f)


def readback(admin, users):
    f = read(FIXTURE)
    assert f['complete']
    owner = users['owner']
    base = API + '/instances/' + f['instanceId']
    for name in ('firstSnapshot', 'deletedSnapshot'):
        before = f[name]
        check(call('GET', base + '/qsos/' + before['qsoId'], owner) == before,
              'restart preserves export fixture facts: ' + name)
    body = export_request([f['firstSnapshot']['qsoId']])
    shown = preview(owner, f['instanceId'], body)
    check(not next(x for x in shown['rows'][0]['fields'] if x['name'] == 'CALL')['editable'],
          'callsign is a fixed fact, not a temporary text correction')
    preview(owner, f['instanceId'], {**body, 'corrections': [
        {'qsoId': f['firstSnapshot']['qsoId'], 'fieldName': 'CALL', 'value': 'BG1WRONG'}]}, (400,))
    check('BEIJING Park' in download(owner, f['instanceId'], body, shown),
          'ordinary package can export after actual restart')


if __name__ == '__main__':
    sys.stdout.reconfigure(encoding='utf-8')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=('smoke', 'readback'))
    mode = parser.parse_args().mode
    passed = False
    try:
        state, source = read(STATE), read(ROOT / '.dev/m2-03-fixture.json')
        assert state['base'] == source['base'] == BASE == 'http://127.0.0.1:8091'
        globals()[mode](state['admin'], source['users'])
        passed = True
    finally:
        write_json(ROOT / f'docs/delivery/evidence/m3-04-http-{mode}.json',
                   {'recordedAt': datetime.now(timezone.utc).isoformat(), 'target': BASE,
                    'passed': passed, 'checks': CHECKS})
