"""M3-02 import and provenance checks against isolated Halo 8091 only.

Run only after deploying the M3-02 package to the isolated environment. User
credentials, source records, identifiers, and complete snapshots stay in .dev;
checked-in HTTP evidence contains assertion labels and statuses only.
"""
import argparse
from datetime import datetime, timezone
import hashlib
import json
import sys
import time
from urllib.parse import urlencode, urlsplit
import uuid

from m0_smoke import API, BASE, ROOT, STATE, request
from m1_01_smoke import write_json
from m2_05_smoke import legacy_snapshot

SOURCE = ROOT / '.dev/m2-03-fixture.json'
M301_FIXTURE = ROOT / '.dev/m3-01-fixture.json'
M301_CAPTURE = ROOT / '.dev/m3-01-upgrade-before.json'
BASELINE = ROOT / '.dev/m3-02-before.json'
FIXTURE = ROOT / '.dev/m3-02-fixture.json'
API_IMPORTS = API + '/instances/{callsign_id}/imports'
CHECKS = []
CURRENT_STEP = 'start'


def read(path):
    return json.loads(path.read_text(encoding='utf-8'))


def key():
    return str(uuid.uuid4())


def check(condition, label, status=None):
    CHECKS.append({'check': label, 'passed': bool(condition), **({'status': status} if status is not None else {})})
    assert condition, label
    print('PASS:', label, flush=True)


def call(method, path, body=None, user=None, statuses=(200,), label='controlled HTTP',
         content_type='application/json'):
    status, result = request(method, path, body, user=user, content_type=content_type)
    passed = status in statuses
    CHECKS.append({'check': label, 'status': status, 'passed': passed})
    assert passed, f'{label}: expected status in {statuses}, got {status}'
    return result


def preserves(before, after):
    """Check an older snapshot as a subset of a response that may gain fields."""
    if isinstance(before, dict):
        return isinstance(after, dict) and all(k in after and preserves(v, after[k]) for k, v in before.items())
    if isinstance(before, list):
        return isinstance(after, list) and len(before) == len(after) and all(
            preserves(a, b) for a, b in zip(before, after))
    return before == after


def capture(admin, source):
    global CURRENT_STEP
    CURRENT_STEP = 'capture existing business and M3-01 snapshots'
    assert M301_FIXTURE.exists() and M301_CAPTURE.exists(), 'M3-01 private snapshots must exist before capture'
    snapshot = legacy_snapshot(admin)
    m301_fixture = read(M301_FIXTURE)
    assert m301_fixture['complete'], 'M3-01 fixture must be complete before capture'
    prior = read(M301_CAPTURE)
    check(preserves(prior, snapshot), 'M3-01 legacy business snapshot still matches')
    verify_m301_objects(admin, m301_fixture)
    before = {
        'base': 'isolated Halo 8091',
        'legacy': snapshot,
        'm301Fixture': m301_fixture,
        'm301Capture': read(M301_CAPTURE),
    }
    if BASELINE.exists():
        check(preserves(read(BASELINE), before), 'existing M3-02 pre-deploy snapshot still matches')
    else:
        write_json(BASELINE, before)
        check(True, 'M3-02 legacy and prior M3-01 snapshots saved privately')


def multipart(raw, filename, format_name):
    boundary = 'm302-' + uuid.uuid4().hex
    header = (
        f'--{boundary}\r\nContent-Disposition: form-data; name="format"\r\n\r\n{format_name}\r\n'
        f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{filename}"\r\n'
        'Content-Type: application/octet-stream\r\n\r\n'
    ).encode('ascii')
    trailer = f'\r\n--{boundary}--\r\n'.encode('ascii')
    return header + raw + trailer, 'multipart/form-data; boundary=' + boundary


def upload(owner, instance_id, raw, filename, format_name, label):
    global CURRENT_STEP
    CURRENT_STEP = 'upload ' + label
    body, content_type = multipart(raw, filename, format_name)
    return call('POST', API_IMPORTS.format(callsign_id=instance_id), body, owner, (200, 201),
                'upload ' + label, content_type)


def preview(owner, instance_id, batch, format_name, label):
    global CURRENT_STEP
    CURRENT_STEP = 'preview ' + label
    path = API_IMPORTS.format(callsign_id=instance_id) + '/' + batch['id'] + '/preview?'
    return call('GET', path + urlencode({'format': format_name, 'page': 1, 'size': 100}),
                user=owner, label='preview ' + label)


def confirm(owner, instance_id, batch, format_name, label, acknowledge_missing=True):
    global CURRENT_STEP
    CURRENT_STEP = 'confirm ' + label
    body = {'version': batch['version'], 'format': format_name, 'activityId': None,
            'sourceLabel': 'M3-02 smoke', 'acknowledgeMissingIdentity': acknowledge_missing}
    return call('POST', API_IMPORTS.format(callsign_id=instance_id) + '/' + batch['id'] + '/confirm',
                body, owner, label='confirm ' + label)


def wait_complete(owner, instance_id, batch_id, label, timeout=55):
    """Poll only this bounded run; a deployment/restart is not attempted here."""
    global CURRENT_STEP
    CURRENT_STEP = 'wait for ' + label
    deadline = time.monotonic() + min(timeout, 60)
    path = API_IMPORTS.format(callsign_id=instance_id) + '/' + batch_id
    while time.monotonic() < deadline:
        batch = call('GET', path, user=owner, label='poll ' + label)
        if batch['state'] == 'COMPLETED':
            return batch
        assert batch['state'] not in ('PAUSED', 'DRAFT'), f'{label}: task entered {batch["state"]}'
        time.sleep(1)
    raise AssertionError(f'{label}: task did not complete within {min(timeout, 60)} seconds')


def entries(owner, instance_id, batch_id, label):
    path = API_IMPORTS.format(callsign_id=instance_id) + '/' + batch_id + '/entries?page=1&size=100'
    return call('GET', path, user=owner, label='read entries ' + label)['items']


def ensure_file_readable(owner, instance_id, batch, raw, label):
    global CURRENT_STEP
    CURRENT_STEP = 'read original ' + label
    path = API_IMPORTS.format(callsign_id=instance_id) + '/' + batch['id'] + '/original'
    info = call('GET', path, user=owner, label='read original metadata ' + label)
    check(info['attachmentExists'] and info['fileExists'] and info['fileSize'] == len(raw),
          'original metadata and size match ' + label)
    check(batch['sha256'] == hashlib.sha256(raw).hexdigest(), 'stored source hash matches ' + label)
    permalink = info.get('permalink')
    assert permalink, 'native attachment permalink is missing'
    parsed = urlsplit(permalink)
    if parsed.scheme or parsed.netloc:
        assert parsed.scheme in ('http', 'https') and parsed.hostname in ('localhost', '127.0.0.1') \
            and parsed.port == 8091, 'native permalink is outside isolated Halo 8091'
    else:
        assert permalink.startswith('/') and not permalink.startswith('//'), \
            'relative native permalink must be rooted at the isolated Halo origin'
    public_path = parsed.path + (('?' + parsed.query) if parsed.query else '')
    status, payload = request('GET', public_path, base=BASE)
    check(status == 200 and isinstance(payload, str) and payload.encode('utf-8') == raw,
          'public native link returns exact original bytes ' + label, status)
    return {'attachmentExists': info['attachmentExists'], 'fileExists': info['fileExists'],
            'fileSize': info['fileSize'], 'sha256': batch['sha256']}


def qso_path(instance_id, qso_id):
    return API + '/instances/' + instance_id + '/qsos/' + qso_id


def qso_get(owner, instance_id, qso_id, label):
    return call('GET', qso_path(instance_id, qso_id), user=owner, label='read QSO ' + label)


def task_snapshot(owner, instance_id, batch_ids, qso_ids):
    state = {}
    for label, batch_id in batch_ids.items():
        path = API_IMPORTS.format(callsign_id=instance_id) + '/' + batch_id
        batch = call('GET', path, user=owner, label='snapshot batch ' + label)
        row_entries = entries(owner, instance_id, batch_id, label)
        state[label] = {'id': batch['id'], 'version': batch['version'], 'state': batch['state'],
                        'total': batch['total'], 'counts': batch['counts'],
                        'sha256': batch['sha256'], 'entriesHash': digest(row_entries)}
    state['qsos'] = {}
    for label, qso_id in qso_ids.items():
        qso = qso_get(owner, instance_id, qso_id, label)
        state['qsos'][label] = {'id': qso['qsoId'], 'callsignId': qso['callsignId'],
                                'version': qso['version'], 'activityId': qso['activityId'],
                                'fieldsHash': digest(qso), 'originHash': digest(qso['importOrigin'])}
    return state


def digest(value):
    encoded = json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(',', ':')).encode('utf-8')
    return hashlib.sha256(encoded).hexdigest()


def verify_m301_objects(admin, fixture):
    base = API + '/instances/' + fixture['instanceId']
    final = call('GET', base + '/qsos/' + fixture['qsoId'], user=admin, label='read preserved M3-01 QSO')
    confirmed = call('GET', base + '/qsos/' + fixture['confirmed']['qsoId'], user=admin,
                     label='read preserved M3-01 confirmed QSO')
    activity = call('GET', base + '/activities/' + fixture['activity']['id'], user=admin,
                    label='read preserved M3-01 activity')
    check(preserves(fixture['final'], final) and preserves(fixture['confirmed'], confirmed)
          and preserves(fixture['activity'], activity),
          'M3-01 QSO and activity snapshots still match their live objects')


def smoke(admin, source, resume_draft=False, resume_utf8=False):
    global CURRENT_STEP
    resume_utf8_completed = False
    resume_after_similar = False
    resume_after_malformed = False
    assert BASELINE.exists(), 'Run capture before deploying M3-02'
    owner = source['users']['owner']
    viewer = source['users']['viewer']
    if resume_draft:
        assert FIXTURE.exists(), 'resume-draft requires the existing private partial fixture'
        fixture = read(FIXTURE)
        assert fixture.get('complete') is False and fixture.get('qsoIds') == {}, \
            'resume-draft is limited to an incomplete fixture with no imported QSO IDs'
        assert fixture.get('instanceId') and fixture.get('otherInstanceId'), \
            'resume-draft requires both previously created test instances'
        assert list(fixture.get('batches', {}).keys()) == ['ascii'], \
            'resume-draft requires exactly the original ASCII batch'
        batch_path = API_IMPORTS.format(callsign_id=fixture['instanceId']) + '/' + fixture['batches']['ascii']
        draft = call('GET', batch_path, user=owner, label='verify saved ASCII draft before resume')
        assert draft['state'] == 'DRAFT', 'resume-draft requires the saved ASCII batch to remain DRAFT'
    elif resume_utf8:
        assert FIXTURE.exists(), 'resume-utf8 requires the existing private partial fixture'
        fixture = read(FIXTURE)
        assert fixture.get('complete') is False, \
            'resume-utf8 requires the partial fixture produced through the saved ASCII QSO checks'
        assert fixture.get('instanceId') and fixture.get('otherInstanceId'), \
            'resume-utf8 requires both previously created test instances'
        batch_labels = set(fixture.get('batches', {}))
        assert batch_labels in (
            {'ascii', 'utf8'},
            {'ascii', 'utf8-invalid-sample', 'utf8'},
            {'ascii', 'utf8-invalid-sample', 'utf8', 'adx', 'similar'},
            {'ascii', 'utf8-invalid-sample', 'utf8', 'adx', 'similar', 'otherStation', 'malformed'},
        ), \
            'resume-utf8 requires the known pre-fix or post-import partial fixture'
        ascii_path = API_IMPORTS.format(callsign_id=fixture['instanceId']) + '/' + fixture['batches']['ascii']
        ascii_saved = call('GET', ascii_path, user=owner, label='verify completed ASCII batch before UTF-8 resume')
        assert ascii_saved['state'] == 'COMPLETED' and ascii_saved['counts'].get('IMPORTED') == 2 \
            and ascii_saved['counts'].get('INVALID') == 1, \
            'resume-utf8 requires the original ASCII batch to remain completed with its expected counts'
        invalid_label = 'utf8-invalid-sample' if 'utf8-invalid-sample' in batch_labels else 'utf8'
        utf8_path = API_IMPORTS.format(callsign_id=fixture['instanceId']) + '/' + fixture['batches'][invalid_label]
        utf8_saved = call('GET', utf8_path, user=owner, label='verify failed UTF-8 sample remains draft')
        assert utf8_saved['state'] == 'DRAFT', 'resume-utf8 requires the failed UTF-8 batch to remain DRAFT'
        if 'utf8-invalid-sample' in batch_labels:
            expected_qso_labels = ({'ascii', 'missing', 'utf8', 'adx', 'otherStation'}
                                   if 'malformed' in batch_labels else
                                   {'ascii', 'missing', 'utf8', 'adx'} if 'similar' in batch_labels else
                                   {'ascii', 'missing'})
            assert set(fixture.get('qsoIds', {})) == expected_qso_labels, \
                'resume-utf8 requires QSO identities from the exact saved continuation stage'
            corrected_path = API_IMPORTS.format(callsign_id=fixture['instanceId']) + '/' + fixture['batches']['utf8']
            corrected_saved = call('GET', corrected_path, user=owner,
                                   label='verify corrected UTF-8 batch before continuation')
            assert corrected_saved['state'] == 'COMPLETED' and corrected_saved['counts'].get('IMPORTED') == 1 \
                and corrected_saved['counts'].get('INVALID', 0) == 0, \
                'resume-utf8 continuation requires the corrected batch to be imported exactly once'
            resume_utf8_completed = True
        if 'similar' in batch_labels:
            adx_saved = call('GET', API_IMPORTS.format(callsign_id=fixture['instanceId'])
                             + '/' + fixture['batches']['adx'], user=owner,
                             label='verify completed ADX batch before continuation')
            similar_saved = call('GET', API_IMPORTS.format(callsign_id=fixture['instanceId'])
                                 + '/' + fixture['batches']['similar'], user=owner,
                                 label='verify completed review batch before continuation')
            assert adx_saved['state'] == 'COMPLETED' and adx_saved['counts'].get('IMPORTED') == 1 \
                and similar_saved['state'] == 'COMPLETED' \
                and similar_saved['counts'].get('REVIEW') == 1, \
                'resume-utf8 requires the ADX and similar batches to retain their expected completed counts'
            saved_similar_entries = entries(owner, fixture['instanceId'], fixture['batches']['similar'],
                                             'saved similar QSO')
            assert len(saved_similar_entries) == 1 and saved_similar_entries[0]['state'] == 'REVIEW' \
                and not saved_similar_entries[0].get('qsoId'), \
                'resume-utf8 requires one saved REVIEW entry without a QSO link'
            resume_after_similar = True
        if 'malformed' in batch_labels:
            other_station_saved = call('GET', API_IMPORTS.format(callsign_id=fixture['instanceId'])
                                       + '/' + fixture['batches']['otherStation'], user=owner,
                                       label='verify completed different-station batch before continuation')
            malformed_saved = call('GET', API_IMPORTS.format(callsign_id=fixture['instanceId'])
                                   + '/' + fixture['batches']['malformed'], user=owner,
                                   label='verify malformed batch remains a draft')
            assert other_station_saved['state'] == 'COMPLETED' \
                and other_station_saved['counts'].get('IMPORTED') == 1 \
                and malformed_saved['state'] == 'DRAFT', \
                'resume-utf8 continuation requires completed different-station import and malformed draft'
            resume_after_malformed = True
    else:
        assert not FIXTURE.exists(), 'Existing M3-02 fixture must be inspected; refusing to overwrite it'
        fixture = {'base': 'isolated Halo 8091', 'complete': False, 'batches': {}, 'qsoIds': {}}
        CURRENT_STEP = 'create dedicated import instances'
        instance = call('POST', API + '/instances', {'requestId': key(), 'callsign': 'BI1M302'}, owner,
                        (201,), 'create dedicated M3-02 instance')
        fixture.update(instanceId=instance['callsignId'],
                       defaultActivityId=instance['defaultActivity']['activityId'])
        write_json(FIXTURE, fixture)
        other = call('POST', API + '/instances', {'requestId': key(), 'callsign': 'BI1M302'}, owner,
                     (201,), 'create same-call-sign isolation instance')
        fixture.update(otherInstanceId=other['callsignId'])
        write_json(FIXTURE, fixture)
    base = API_IMPORTS.format(callsign_id=fixture['instanceId'])

    ascii_adi = (
        'Generated by M302 smoke <USERDEF1:5:S>COLOR<EOH>'
        '<CALL:6:S>BG4ABC<QSO_DATE:8:D>20261022<TIME_ON:4:T>1012'
        '<STATION_CALLSIGN:7:S>BI1M302<MODE:3:E>FT8<QTH:5:S>QTH-A'
        '<APP_M302_COLOR:4:S>blue<COLOR:4:S>blue<EOR>'
        '<CALL:7:S>BG4MISS<TIME_ON:4:T>1115<STATION_CALLSIGN:7:S>BI1M302'
        '<MODE:3:E>FT8<EOR>'
        '<CALL:7:S>BG4BAD1<QSO_DATE:8:D>20260230<TIME_ON:4:T>1215'
        '<STATION_CALLSIGN:7:S>BI1M302<MODE:3:E>FT8<EOR>'
    ).encode('ascii')
    if resume_draft:
        ascii_batch = upload(owner, fixture['instanceId'], ascii_adi, 'm302-ascii.adi', 'ADI', 'resumed ASCII ADI')
        check(ascii_batch['id'] == fixture['batches']['ascii'],
              'byte-identical upload reuses the saved ASCII draft')
    elif not resume_utf8:
        ascii_batch = upload(owner, fixture['instanceId'], ascii_adi, 'm302-ascii.adi', 'ADI', 'ASCII ADI')
        fixture['batches']['ascii'] = ascii_batch['id']
        write_json(FIXTURE, fixture)
    if resume_utf8:
        ascii_batch = call('GET', base + '/' + fixture['batches']['ascii'], user=owner,
                           label='read saved ASCII batch for UTF-8 resume')
        ascii_done = ascii_batch
        ascii_entries = entries(owner, fixture['instanceId'], ascii_batch['id'], 'saved ASCII ADI')
        assert [entry['state'] for entry in ascii_entries] == ['IMPORTED', 'IMPORTED', 'INVALID'], \
            'resume-utf8 requires the existing ASCII entries to remain unchanged'
        ascii_qso = qso_get(owner, fixture['instanceId'], ascii_entries[0]['qsoId'], 'saved ASCII ADI')
        missing_qso = qso_get(owner, fixture['instanceId'], ascii_entries[1]['qsoId'], 'saved missing date')
        assert fixture['qsoIds']['ascii'] == ascii_qso['qsoId'] \
            and fixture['qsoIds']['missing'] == missing_qso['qsoId'], \
            'resume-utf8 requires saved ASCII QSO identities to match the partial fixture'
    else:
        ascii_preview = preview(owner, fixture['instanceId'], ascii_batch, 'ADI', 'ASCII ADI')
        check(ascii_preview['issues'] == [] and ascii_preview['total'] == 3 and ascii_preview['invalid'] == 1,
              'ASCII ADI preview separates row value error from file structure error')
        check(ascii_preview['items'][1]['mapping']['missing'] == ['QSO_DATE'],
              'historical missing date remains unknown in preview')
        confirm(owner, fixture['instanceId'], ascii_batch, 'ADI', 'ASCII ADI')
        ascii_done = wait_complete(owner, fixture['instanceId'], ascii_batch['id'], 'ASCII ADI')
        ascii_entries = entries(owner, fixture['instanceId'], ascii_batch['id'], 'ASCII ADI')
        check([entry['state'] for entry in ascii_entries] == ['IMPORTED', 'IMPORTED', 'INVALID'],
              'valid historical rows import while an invalid row is retained and skipped')
        check(ascii_done['counts'].get('IMPORTED') == 2 and ascii_done['counts'].get('INVALID') == 1,
              'persistent batch counts reflect imported and invalid rows')
        ascii_qso = qso_get(owner, fixture['instanceId'], ascii_entries[0]['qsoId'], 'ASCII ADI')
        missing_qso = qso_get(owner, fixture['instanceId'], ascii_entries[1]['qsoId'], 'missing date')
        fixture['qsoIds'].update(ascii=ascii_qso['qsoId'], missing=missing_qso['qsoId'])
        check(ascii_qso['activityId'] == fixture['defaultActivityId'] and ascii_qso['qth'] == 'QTH-A'
              and ascii_qso['band'] is None and ascii_qso['freq'] is None and ascii_qso['myCity'] is None
              and ascii_qso['rig'] is None,
              'import uses only source facts and selected instance default activity')
        check(missing_qso['qsoDate'] is None and missing_qso['timeOn'] == '11:15'
              and missing_qso['qth'] is None and missing_qso['band'] is None,
              'missing historical facts remain null in saved QSO')
        check(ascii_qso['importOrigin']['definitions'][0]['name'] == 'COLOR'
              and {field['name'] for field in ascii_qso['importOrigin']['fields']}
              .issuperset({'APP_M302_COLOR', 'COLOR'}),
              'ADI APP and USERDEF source fields and declaration remain on imported QSO')
        write_json(FIXTURE, fixture)

        CURRENT_STEP = 'edit incomplete imported history and reject incomplete manual create'
        edit_fields = ('qsoDate timeOn stationCallsign call mode band freq myCity myGridsquare qth address '
                       'gridsquare callSubject myRig myAntenna myFeedline txPwr rig antenna feedline rxPwr').split()
        edit = {field: missing_qso.get(field) for field in edit_fields}
        edit.update(version=missing_qso['version'], myCity='Manual history edit', details=missing_qso.get('details'))
        edited = call('PUT', qso_path(fixture['instanceId'], missing_qso['qsoId']), edit, owner,
                      label='edit incomplete imported history')
        check(edited['qsoDate'] is None and edited['myCity'] == 'Manual history edit',
              'historical import edit accepts and preserves null date')
        manual = {'requestId': key(), 'timeOn': '11:15', 'stationCallsign': 'BI1M302',
                  'call': 'BG4MAN', 'mode': 'FT8'}
        call('POST', API + '/instances/' + fixture['instanceId'] + '/qsos', manual, owner, (400,),
             'normal QSO creation remains strict when date is missing')

        CURRENT_STEP = 'verify identical file reuses batch'
        same_batch = upload(owner, fixture['instanceId'], ascii_adi, 'm302-ascii-retry.adi', 'ADI', 'same bytes')
        check(same_batch['id'] == ascii_batch['id'], 'same bytes and format reuse the original batch')
        check(entries(owner, fixture['instanceId'], ascii_batch['id'], 'same bytes') == ascii_entries,
              'batch reuse does not create duplicate rows')

    utf8_invalid_adi = (
        '<CALL:6:S>BG4UTF<QSO_DATE:8:D>20261023<TIME_ON:4:T>1540'
        '<STATION_CALLSIGN:7:S>BI1M302<MODE:3:E>FT8'
        '<QTH:3:S>东京🗼<RIG:4:S>无线电📻<EOR>'
    ).encode('utf-8')
    utf8_adi = (
        '<CALL:6:S>BG4UTF<QSO_DATE:8:D>20261023<TIME_ON:4:T>1540'
        '<STATION_CALLSIGN:7:S>BI1M302<MODE:3:E>FT8'
        '<QTH:3:S>东京🗼<RIG:4:M>无线电📻<EOR>'
    ).encode('utf-8')
    if resume_utf8:
        assert utf8_saved['sha256'] == hashlib.sha256(utf8_invalid_adi).hexdigest(), \
            'resume-utf8 requires the failed batch bytes to match the known pre-fix sample'
        failed_preview = preview(owner, fixture['instanceId'], utf8_saved, 'ADI_UTF8',
                                 'saved invalid UTF-8 sample')
        mapping = failed_preview['items'][0]['mapping']
        assert failed_preview['total'] == 1 and failed_preview['invalid'] == 1 \
            and [issue['code'] for issue in mapping['issues']] == ['INVALID_FIELD_TYPE'] \
            and any(field['name'] == 'RIG' and field['type'] == 'S' for field in mapping['sourceFields']), \
            'resume-utf8 requires only the known invalid RIG:S declaration in the saved sample'
        check(True, 'saved UTF-8 draft matches the diagnosed sample type error')
        if resume_utf8_completed:
            assert utf8_saved['sha256'] == hashlib.sha256(utf8_invalid_adi).hexdigest(), \
                'resume-utf8 requires the retained failed sample to match its recorded bytes'
            utf8_batch = corrected_saved
        else:
            fixture['batches']['utf8-invalid-sample'] = fixture['batches']['utf8']
            utf8_batch = upload(owner, fixture['instanceId'], utf8_adi, 'm302-utf8-corrected.adi',
                                'ADI_UTF8', 'corrected UTF-8 ADI')
    else:
        utf8_batch = upload(owner, fixture['instanceId'], utf8_adi, 'm302-utf8.adi', 'ADI_UTF8', 'UTF-8 ADI')
    fixture['batches']['utf8'] = utf8_batch['id']
    write_json(FIXTURE, fixture)
    if resume_utf8_completed:
        check(utf8_batch['state'] == 'COMPLETED' and utf8_batch['counts'].get('IMPORTED') == 1,
              'corrected UTF-8 batch remains completed after its prior import')
    else:
        utf8_preview = preview(owner, fixture['instanceId'], utf8_batch, 'ADI_UTF8', 'UTF-8 ADI')
        check(utf8_preview['issues'] == [] and utf8_preview['invalid'] == 0,
              'explicit UTF-8 ADI accepts Unicode ordinary text')
    if not resume_utf8_completed:
        confirm(owner, fixture['instanceId'], utf8_batch, 'ADI_UTF8', 'UTF-8 ADI')
        utf8_done = wait_complete(owner, fixture['instanceId'], utf8_batch['id'], 'UTF-8 ADI')
    else:
        utf8_done = utf8_batch
    utf8_entry = entries(owner, fixture['instanceId'], utf8_batch['id'], 'UTF-8 ADI')[0]
    utf8_qso = qso_get(owner, fixture['instanceId'], utf8_entry['qsoId'], 'UTF-8 ADI')
    fixture['qsoIds']['utf8'] = utf8_qso['qsoId']
    check(utf8_done['state'] == 'COMPLETED' and utf8_qso['qth'] == '东京🗼'
          and utf8_qso['rig'] == '无线电📻' and (utf8_qso.get('details') or {}).get('qthIntl') is None,
          'UTF-8 ADI preserves ordinary Unicode fields without inventing international fields')
    write_json(FIXTURE, fixture)

    adx = '''<?xml version="1.0" encoding="UTF-8"?>
<ADX><HEADER><PROGRAMID>M302 smoke</PROGRAMID>
<USERDEF FIELDID="1" TYPE="E" ENUM="{S,M}">SIZE</USERDEF></HEADER>
<RECORDS><RECORD><CALL>BG4ADX</CALL><QSO_DATE>20261024</QSO_DATE><TIME_ON>160500</TIME_ON>
<STATION_CALLSIGN>BI1M302</STATION_CALLSIGN><MODE>FT8</MODE><QTH_INTL>東京</QTH_INTL>
<APP PROGRAMID="M302" FIELDNAME="COLOR" TYPE="S">blue</APP>
<USERDEF FIELDNAME="SIZE">M</USERDEF></RECORD></RECORDS></ADX>'''.encode('utf-8')
    if resume_after_similar:
        adx_batch = call('GET', base + '/' + fixture['batches']['adx'], user=owner,
                         label='read saved ADX batch for continuation')
    else:
        adx_batch = upload(owner, fixture['instanceId'], adx, 'm302-adx.xml', 'ADX', 'ADX with extensions')
        fixture['batches']['adx'] = adx_batch['id']
        write_json(FIXTURE, fixture)
        adx_preview = preview(owner, fixture['instanceId'], adx_batch, 'ADX', 'ADX with extensions')
        check(adx_preview['issues'] == [] and len(adx_preview['definitions']) == 1,
              'ADX preview retains a valid USERDEF declaration')
        confirm(owner, fixture['instanceId'], adx_batch, 'ADX', 'ADX with extensions')
        wait_complete(owner, fixture['instanceId'], adx_batch['id'], 'ADX with extensions')
    adx_entry = entries(owner, fixture['instanceId'], adx_batch['id'], 'ADX with extensions')[0]
    adx_qso = qso_get(owner, fixture['instanceId'], adx_entry['qsoId'], 'ADX with extensions')
    fixture['qsoIds']['adx'] = adx_qso['qsoId']
    origin_names = {field['name'] for field in adx_qso['importOrigin']['fields']}
    check({'APP_M302_COLOR', 'SIZE'}.issubset(origin_names)
          and adx_qso['importOrigin']['definitions'][0]['enumeration'] == '{S,M}',
          'ADX APP and USERDEF values and source definition survive QSO persistence')
    write_json(FIXTURE, fixture)

    duplicate_file = (
        '<CALL:6:S>BG4ABC<QSO_DATE:8:D>20261022<TIME_ON:4:T>1012'
        '<STATION_CALLSIGN:7:S>BI1M302<MODE:3:E>FT8<COMMENT:11:S>second copy<EOR>'
    ).encode('ascii')
    if resume_after_similar:
        duplicate_batch = call('GET', base + '/' + fixture['batches']['similar'], user=owner,
                               label='read saved similar-QSO batch for continuation')
    else:
        duplicate_batch = upload(owner, fixture['instanceId'], duplicate_file, 'm302-similar.adi', 'ADI', 'similar QSO')
        fixture['batches']['similar'] = duplicate_batch['id']
        write_json(FIXTURE, fixture)
        confirm(owner, fixture['instanceId'], duplicate_batch, 'ADI', 'similar QSO')
        wait_complete(owner, fixture['instanceId'], duplicate_batch['id'], 'similar QSO')
    similar_entry = entries(owner, fixture['instanceId'], duplicate_batch['id'], 'similar QSO')[0]
    check(similar_entry['state'] == 'REVIEW' and not similar_entry.get('qsoId'),
          'matching station, callsign, date and minute wait for review without merging')

    other_station_file = (
        '<CALL:6:S>BG4ABC<QSO_DATE:8:D>20261022<TIME_ON:4:T>1012'
        '<STATION_CALLSIGN:9:S>BI1M302/P<MODE:3:E>FT8<COMMENT:13:S>other station<EOR>'
    ).encode('ascii')
    if resume_after_malformed:
        other_station_batch = call('GET', base + '/' + fixture['batches']['otherStation'], user=owner,
                                   label='read saved different-station batch for continuation')
    else:
        other_station_batch = upload(owner, fixture['instanceId'], other_station_file,
                                     'm302-other-station.adi', 'ADI', 'different station')
        fixture['batches']['otherStation'] = other_station_batch['id']
        write_json(FIXTURE, fixture)
        confirm(owner, fixture['instanceId'], other_station_batch, 'ADI', 'different station')
        wait_complete(owner, fixture['instanceId'], other_station_batch['id'], 'different station')
    other_station_entry = entries(owner, fixture['instanceId'], other_station_batch['id'], 'different station')[0]
    check(other_station_entry['state'] == 'IMPORTED' and other_station_entry['qsoId'],
          'same counterpart and time from a different station remains a separate import')
    fixture['qsoIds']['otherStation'] = other_station_entry['qsoId']
    write_json(FIXTURE, fixture)

    if resume_after_malformed:
        malformed = call('GET', base + '/' + fixture['batches']['malformed'], user=owner,
                         label='read saved malformed batch for continuation')
        check(malformed['state'] == 'DRAFT', 'saved malformed batch remains a reviewable draft')
    else:
        malformed = upload(owner, fixture['instanceId'], b'<CALL:3>ABC',
                           'm302-malformed.adi', 'ADI', 'malformed ADI')
        fixture['batches']['malformed'] = malformed['id']
        write_json(FIXTURE, fixture)
        malformed_preview = preview(owner, fixture['instanceId'], malformed, 'ADI', 'malformed ADI')
        check(bool(malformed_preview['issues']), 'structurally invalid source reports file-level parser issues')
        call('POST', base + '/' + malformed['id'] + '/confirm',
             {'version': malformed['version'], 'format': 'ADI', 'activityId': None,
              'sourceLabel': 'M3-02 smoke', 'acknowledgeMissingIdentity': True},
             owner, (400,), 'file-level parse error rejects confirmation')
        malformed_after = call('GET', base + '/' + malformed['id'], user=owner,
                               label='verify malformed batch remains draft')
        check(malformed_after['state'] == 'DRAFT', 'file-level error leaves a reviewable draft')

    CURRENT_STEP = 'verify instance and visitor access boundaries'
    other_base = API_IMPORTS.format(callsign_id=fixture['otherInstanceId'])
    call('GET', other_base + '/' + ascii_batch['id'], user=owner, statuses=(404,),
         label='batch cannot be read through a different instance path')
    for suffix in ('/' + ascii_batch['id'] + '/preview?format=ADI',
                   '/' + ascii_batch['id'] + '/entries', '/' + ascii_batch['id'] + '/original'):
        call('GET', base + suffix, user=viewer, statuses=(401, 403),
             label='visitor without instance access cannot read import data')
    call('GET', other_base + '/' + ascii_batch['id'] + '/entries', user=owner, statuses=(404,),
         label='entry lookup cannot cross instance boundary')

    raw_sources = {'ascii': ascii_adi, 'utf8': utf8_adi, 'adx': adx}
    if resume_utf8:
        raw_sources['utf8-invalid-sample'] = utf8_invalid_adi
    originals = {}
    for label, raw in raw_sources.items():
        batch = call('GET', base + '/' + fixture['batches'][label], user=owner, label='read ' + label + ' batch')
        originals[label] = ensure_file_readable(owner, fixture['instanceId'], batch, raw, label)

    CURRENT_STEP = 'protect and remove one source attachment'
    ascii_current = call('GET', base + '/' + ascii_batch['id'], user=owner, label='read source before delete')
    rows_before = entries(owner, fixture['instanceId'], ascii_batch['id'], 'before source delete')
    attachment_path = '/apis/storage.halo.run/v1alpha1/attachments/' + ascii_current['attachmentName']
    denied_delete = call('DELETE', attachment_path, user=owner, statuses=(403,),
                         label='ordinary owner receives guarded 403 deleting protected original')
    check(isinstance(denied_delete, dict)
          and '导入原件仅允许超级管理员修改或删除' in denied_delete.get('message', ''),
          'ImportOriginalGuard returns its protected-original denial message')
    call('DELETE', attachment_path, user=admin, statuses=(200, 202, 204),
         label='superadmin can delete one protected original')
    missing_original = call('GET', base + '/' + ascii_batch['id'] + '/original', user=owner,
                            label='deleted original reports missing state')
    check(not missing_original['attachmentExists'] and not missing_original['fileExists'],
          'deleted source is reported missing while its batch remains')
    rows_after = entries(owner, fixture['instanceId'], ascii_batch['id'], 'after source delete')
    check(rows_before == rows_after, 'deleting source leaves saved row entries unchanged')
    ascii_after_delete = call('GET', base + '/' + ascii_batch['id'], user=owner,
                              label='verify batch remains after original delete')
    check(ascii_after_delete['id'] == ascii_batch['id'] and ascii_after_delete['counts'] == ascii_done['counts'],
          'deleting original preserves batch and result counts')
    fixture['deletedOriginal'] = ascii_batch['id']
    fixture['originals'] = originals
    fixture['restartState'] = task_snapshot(owner, fixture['instanceId'], fixture['batches'], fixture['qsoIds'])
    fixture['complete'] = True
    write_json(FIXTURE, fixture)

    CURRENT_STEP = 'verify old business remains unchanged before restart'
    baseline = read(BASELINE)
    check(preserves(baseline['legacy'], legacy_snapshot(admin)),
          'M3-02 import leaves pre-existing business snapshots unchanged')
    verify_m301_objects(admin, baseline['m301Fixture'])
    check(read(M301_FIXTURE) == baseline['m301Fixture'] and read(M301_CAPTURE) == baseline['m301Capture'],
          'M3-01 fixture and capture remain unchanged during import tests')


def restart(admin, source):
    global CURRENT_STEP
    CURRENT_STEP = 'verify actual post-restart M3-02 records'
    fixture = read(FIXTURE)
    assert fixture['complete'], 'M3-02 smoke run must complete before actual restart verification'
    owner = source['users']['owner']
    state = task_snapshot(owner, fixture['instanceId'], fixture['batches'], fixture['qsoIds'])
    check(state == fixture['restartState'], 'batch IDs, counts, entry snapshots, QSO IDs and origins survive restart')
    deleted = call('GET', API_IMPORTS.format(callsign_id=fixture['instanceId'])
                   + '/' + fixture['deletedOriginal'] + '/original', user=owner,
                   label='verify removed original after restart')
    check(not deleted['attachmentExists'] and not deleted['fileExists'],
          'original remains marked missing after restart')
    utf8_original = call('GET', API_IMPORTS.format(callsign_id=fixture['instanceId'])
                         + '/' + fixture['batches']['utf8'] + '/original', user=owner,
                         label='verify UTF-8 original remains after restart')
    check(utf8_original['attachmentExists'] and utf8_original['fileExists']
          and utf8_original['fileSize'] == fixture['originals']['utf8']['fileSize'],
          'UTF-8 original remains available after the ASCII source is removed')
    baseline = read(BASELINE)
    check(preserves(baseline['legacy'], legacy_snapshot(admin)),
          'legacy business snapshot survives actual M3-02 package restart')
    verify_m301_objects(admin, baseline['m301Fixture'])
    check(read(M301_FIXTURE) == baseline['m301Fixture'] and read(M301_CAPTURE) == baseline['m301Capture'],
          'M3-01 stored fixtures remain unchanged after actual restart')


def resume_draft(admin, source):
    smoke(admin, source, resume_draft=True)


def resume_utf8(admin, source):
    smoke(admin, source, resume_utf8=True)


def main():
    sys.stdout.reconfigure(encoding='utf-8')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=('capture', 'smoke', 'resume-draft', 'resume-utf8', 'restart'))
    args = parser.parse_args()
    passed = False
    try:
        state, source = read(STATE), read(SOURCE)
        assert state['base'] == source['base'] == BASE == 'http://127.0.0.1:8091'
        if args.mode == 'resume-draft':
            resume_draft(state['admin'], source)
        elif args.mode == 'resume-utf8':
            resume_utf8(state['admin'], source)
        else:
            globals()[args.mode](state['admin'], source)
        passed = True
    except Exception as error:
        error_suffix = '-' + args.mode if args.mode.startswith('resume-') else ''
        write_json(ROOT / ('.dev/m3-02-http-error' + error_suffix + '.json'), {
            'mode': args.mode, 'step': CURRENT_STEP, 'type': type(error).__name__})
        print('FAIL:', args.mode, type(error).__name__, '(details in ignored .dev)', flush=True)
    finally:
        report = {'target': 'isolated Halo 8091', 'recordedAt': datetime.now(timezone.utc).isoformat(),
                  'mode': args.mode, 'passed': passed, 'checks': CHECKS}
        report_mode = 'smoke-' + args.mode if args.mode.startswith('resume-') else args.mode
        write_json(ROOT / f'docs/delivery/evidence/m3-02-http-{report_mode}.json', report)
    if not passed:
        raise SystemExit(1)


if __name__ == '__main__':
    main()
