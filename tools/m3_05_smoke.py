"""M3-05 single-QSO/card integration on isolated Halo 8091.

Run smoke once, or smoke --resume after fixing a failed phase. Run readback only
after an actual restart with the ordinary package. This script never deploys,
restarts, changes roles/grants, or edits earlier milestone business fixtures.
Full synthetic business snapshots and failure details stay in .dev.
Rules/rules-readback use a separate fixture for the confirmed incomplete-edit
contract. Old readback ignores only the withdrawn historicalSource snapshot
field in memory; it never rewrites the frozen milestone baseline.
"""

import argparse
from datetime import datetime, timezone
import json
import re
import sys
import uuid
from urllib.parse import urlencode
from xml.etree import ElementTree

from m0_smoke import API, BASE, ROOT, STATE, request
from m1_01_smoke import write_json
import m3_03_smoke as importing


FIXTURE = ROOT / '.dev/m3-05-fixture.json'
CHECKS = []
STEP = 'initialization'
SAVED = None
EDIT_FIELDS = importing.EDIT_FIELDS + ['details']


def read(path):
    return json.loads(path.read_text(encoding='utf-8'))


def save():
    write_json(FIXTURE, SAVED)


def check(condition, label):
    CHECKS.append({'check': label, 'passed': bool(condition)})
    if not condition:
        raise AssertionError(label)
    print('PASS:', label, flush=True)


def call(method, path, body=None, user=None, statuses=(200,), label='M3-05 HTTP',
         content_type='application/json'):
    # Every business write is either creation of our named fixture instance or
    # within that saved instance. Cross-instance tests below are reads only.
    if method != 'GET':
        own = SAVED.get('instance', {}).get('callsignId') if SAVED else None
        allowed = path == API + '/instances' and method == 'POST' \
            and isinstance(body, dict) and body.get('callsign') == 'BI1M305'
        allowed = allowed or (own is not None and path.startswith(API + '/instances/' + own + '/'))
        assert allowed, 'write outside dedicated M3-05 fixture refused'
    status, value = request(method, path, body, user=user, content_type=content_type)
    CHECKS.append({'check': label, 'status': status, 'passed': status in statuses})
    if status not in statuses:
        if SAVED is not None and not SAVED.get('complete'):
            SAVED['httpFailure'] = {'step': STEP, 'label': label, 'status': status,
                                    'response': value}
            save()
        raise AssertionError(f'{label}: expected {statuses}, got {status}')
    return value


# Imported helpers perform no writes on import. Route their HTTP/assertions to
# this run so no M3-03 checks or evidence files are silently used as M3-05 proof.
importing.call = call
importing.check = check


def request_id(name):
    if name not in SAVED['requests']:
        SAVED['requests'][name] = str(uuid.uuid4())
        save()
    return SAVED['requests'][name]


def create_once(name, path, body, owner):
    if name not in SAVED:
        result = call('POST', path, {**body, 'requestId': request_id(name)}, owner,
                      (201,), 'create dedicated ' + name)
        SAVED[name] = result
        save()
    return SAVED[name]


def base():
    return API + '/instances/' + SAVED['instance']['callsignId']


def get_qso(owner, name):
    return call('GET', base() + '/qsos/' + SAVED[name]['qsoId'], user=owner,
                label='read ' + name)


def get_card(owner, name):
    return call('GET', base() + '/cards/' + SAVED[name]['cardId'], user=owner,
                label='read ' + name)


def stock(owner):
    return call('GET', base() + '/cardbatches/' + SAVED['stock']['batchId'], user=owner,
                label='read derived inventory')


def edit_body(value, **changes):
    return {**{name: value.get(name) for name in EDIT_FIELDS},
            'version': value['version'], **changes}


def complete_details():
    # All 45 current details fields; ordinary and international originals are
    # separate values. The ASCII historical record is exported independently.
    return {'operator': 'BI1M305', 'ownerCallsign': 'BI1M305',
            'qsoDateOff': '2026-10-23', 'timeOff': '10:20:30', 'submode': 'USB',
            'freqRx': '14.25123456789', 'bandRx': '20m', 'rstSent': '59', 'rstRcvd': '57',
            'name': '对方姓名', 'age': '35', 'comment': '完整通联说明', 'notes': '内部笔记',
            'qslmsg': '感谢通联', 'qslVia': 'BG4M305', 'propMode': 'TR', 'satMode': 'U/V',
            'satName': 'SYNTHETIC', 'contestId': 'CQ-WW-SSB', 'srx': '123', 'stx': '456',
            'arrlSect': 'CT', 'cnty': 'Synthetic County', 'cont': 'AS', 'cqz': '24',
            'dxcc': '318', 'iota': 'AS-123', 'ituz': '44', 'pfx': 'BG4', 'state': 'BJ',
            'tenTen': '12345', 'qthIntl': '上海', 'addressIntl': '合成地址',
            'myCityIntl': '北京', 'myRigIntl': '我方电台', 'myAntennaIntl': '我方天线',
            'rigIntl': '对方电台', 'nameIntl': '对方姓名', 'commentIntl': '完整通联说明',
            'notesIntl': '内部笔记', 'qslmsgIntl': '感谢通联',
            'myAntennaLength': '12.123456789', 'myFeedlineLength': '22.123456789',
            'antennaLength': '13.123456789', 'feedlineLength': '23.123456789'}


def import_source(owner, name, with_qth=False):
    iid = SAVED['instance']['callsignId']
    fields = [('CALL', 'BG4M305'), ('QSO_DATE', '20261023'), ('TIME_ON', '1112'),
              ('STATION_CALLSIGN', 'BI1M305'), ('MODE', 'FT8'),
              ('APP_M305_ID', 'M305-01'), ('QSL_SENT', 'N'), ('QSL_RCVD', 'Y')]
    if with_qth:
        fields.append(('QTH', 'Source park'))
    if name not in SAVED:
        raw = importing.adi([fields])
        payload, content_type = importing.multipart(raw, 'm305-' + name + '.adi')
        SAVED[name] = call('POST', base() + '/imports', payload, owner, (200, 201),
                           'upload M3-05 ' + name, content_type)
        save()
    batch = call('GET', base() + '/imports/' + SAVED[name]['id'], user=owner,
                 label='read M3-05 ' + name)
    if batch['state'] == 'DRAFT':
        importing.preview(owner, iid, batch, 'M305 ' + name)
        importing.confirm(owner, iid, batch, 'M305 ' + name,
                          library='M305 synthetic source', id_field='APP_M305_ID')
    done = importing.wait_task(owner, base() + '/imports/' + batch['id'], 'M305 ' + name)
    entries = importing.entries(owner, iid, batch['id'], 'M305 ' + name)
    check(len(entries) == 1, 'synthetic import has one receipt: ' + name)
    return done, entries[0]


def export(owner, fmt, correction=False):
    qid = SAVED['historical']['qsoId']
    body = {'scope': 'SELECTED', 'qsoIds': [qid], 'format': fmt,
            'filters': {'deleted': False}, 'versions': [], 'acknowledgeOmissions': True,
            'corrections': ([{'qsoId': qid, 'fieldName': 'QTH', 'value': 'Temporary park'}]
                            if correction else [])}
    shown = call('POST', base() + '/exports/preview', body, owner,
                 label='preview historical ' + fmt)
    check(shown['canDownload'] and len(shown['rows']) == 1,
          'historical ' + fmt + ' can download')
    result = call('POST', base() + '/exports/download', {**body, 'versions': shown['versions']},
                  owner, label='download historical ' + fmt)
    if fmt == 'ADI':
        check(result.isascii() and '<QSL_SENT:1>N' in result and '<QSL_RCVD:1>Y' in result,
              'ADI retains external source confirmation N/Y')
        check(re.search(r'<APP_M305_ID:7(?::[A-Z])?>M305-01', result) is not None,
              'ADI retains source APP field')
        if correction:
            check('<QTH:14>Temporary park' in result, 'ADI applies temporary QTH correction')
    else:
        tree = ElementTree.fromstring(result)
        values = {node.tag.rsplit('}', 1)[-1]: node.text for node in tree.iter()}
        check(values.get('QSL_SENT') == 'N' and values.get('QSL_RCVD') == 'Y',
              'ADX retains external source confirmation N/Y')
    return result


def snapshot(owner):
    iid = SAVED['instance']['callsignId']
    return {'qsos': {name: get_qso(owner, name) for name in ('manual', 'historical')},
            'cards': {name: get_card(owner, name) for name in ('manualCard', 'historicalCard')},
            'stock': stock(owner),
            'sources': call('GET', base() + '/qsos/' + SAVED['historical']['qsoId'] + '/sources',
                            user=owner, label='read retained source confirmations'),
            'imports': {name: {'task': call('GET', base() + '/imports/' + SAVED[name]['id'],
                                           user=owner, label='read import receipt ' + name),
                               'entries': importing.entries(owner, iid, SAVED[name]['id'], name)}
                        for name in ('firstImport', 'mergedImport')},
            'fill': {'task': call('GET', base() + '/qso-fills/' + SAVED['fill']['id'],
                                  user=owner, label='read fill receipt'),
                     'items': importing.fill_items(owner, iid, SAVED['fill']['id'], 'M305 frozen')}}


def smoke(admin, users, resume):
    global SAVED, STEP
    owner = users['owner']
    if FIXTURE.exists():
        SAVED = read(FIXTURE)
        assert SAVED['base'] == BASE and not SAVED['complete'], 'completed fixture is frozen; use readback'
        assert resume, 'partial fixture exists; use smoke --resume after reviewing failure'
    else:
        assert not resume, 'no partial fixture to resume'
        SAVED = {'base': BASE, 'complete': False, 'phase': 0, 'requests': {}}
        save()

    STEP = 'dedicated instances, full manual QSO and first card'
    if SAVED['phase'] < 1:
        first = create_once('instance', API + '/instances', {'callsign': 'BI1M305'}, owner)
        create_once('otherInstance', API + '/instances', {'callsign': 'BI1M305'}, owner)
        design = create_once('design', base() + '/carddesigns', {'name': 'M305 integration'}, owner)
        batch = create_once('stock', base() + '/cardbatches',
                            {'cardDesignId': design['cardDesignId'], 'name': 'M305 stock',
                             'totalQuantity': 5, 'initialAvailable': 5}, owner)
        manual = create_once('manual', base() + '/qsos',
                             {'activityId': first['defaultActivity']['activityId'],
                              'qsoDate': '2026-10-23', 'timeOn': '10:12:34',
                              'stationCallsign': 'BI1M305', 'call': 'BG4M305', 'mode': 'SSB',
                              'band': '20m', 'freq': '14.25123456789', 'myCity': '北京',
                              'myGridsquare': 'OM89', 'qth': '上海', 'address': '合成地址',
                              'gridsquare': 'PM01', 'callSubject': 'BG4M305', 'myRig': '我方电台',
                              'myAntenna': '我方天线', 'myFeedline': 'RG-58', 'txPwr': '12.3456789',
                              'rig': '对方电台', 'antenna': 'Dipole', 'feedline': 'RG-213',
                              'rxPwr': '23.4567891', 'details': complete_details()}, owner)
        card = create_once('manualCard', base() + '/cards',
                           {'batchId': batch['batchId'], 'qsoIds': [manual['qsoId']]}, owner)
        snap = card['qsoSnapshots'][0]
        check('historicalSource' not in snap, 'snapshot API omits withdrawn historical provenance flag')
        check(all(snap.get(k) == manual.get(k) for k in EDIT_FIELDS),
              'all base facts and 45 details fields enter independent card snapshot')
        check(snap['activityId'] == manual['activityId'] and bool(snap['activityName']),
              'snapshot retains source and activity identity')
        SAVED['stockAfterManual'] = stock(owner)
        check(SAVED['stockAfterManual']['occupied'] == 1
              and SAVED['stockAfterManual']['available'] == 4, 'first card occupies exactly one stock item')
        SAVED['phase'] = 1
        save()

    STEP = 'QSO correction preserves existing full card'
    if SAVED['phase'] < 2:
        qso = get_qso(owner, 'manual')
        details = {**qso['details'], 'comment': '源QSO更正', 'myAntennaLength': '99.123456789'}
        changed = call('PUT', base() + '/qsos/' + qso['qsoId'],
                       edit_body(qso, qth='源通联新地址', details=details), owner,
                       label='correct source QSO after card creation')
        check(changed['qth'] == '源通联新地址' and changed['details']['comment'] == '源QSO更正',
              'source correction actually changes QSO facts')
        check(get_card(owner, 'manualCard') == SAVED['manualCard'],
              'existing complete card does not follow QSO corrections')
        check(stock(owner) == SAVED['stockAfterManual'], 'source correction leaves inventory unchanged')
        SAVED['phase'] = 2
        save()

    STEP = 'historical import and editable incomplete snapshot'
    if SAVED['phase'] < 3:
        done, entry = import_source(owner, 'firstImport')
        check(done['counts'].get('IMPORTED') == 1, 'historical source imports one new QSO')
        SAVED['historical'] = {'qsoId': entry['qsoId']}
        save()
        historical = get_qso(owner, 'historical')
        card = create_once('historicalCard', base() + '/cards',
                           {'batchId': SAVED['stock']['batchId'], 'qsoIds': [entry['qsoId']]}, owner)
        snap = card['qsoSnapshots'][0]
        check('historicalSource' not in snap and snap['myCity'] is None
              and snap['band'] is None and snap['freq'] is None,
              'historical snapshot preserves unknown values without withdrawn provenance flag')
        inventory_before_edit = stock(owner)
        current = get_card(owner, 'historicalCard')
        edited = call('PUT', base() + '/cards/' + card['cardId'],
                      edit_body({**current['qsoSnapshots'][0], 'version': current['version']},
                                qth='Card only location', confirmIncomplete=True),
                      owner, label='confirm incomplete historical card edit')
        check(edited['qsoSnapshots'][0]['qth'] == 'Card only location'
              and edited['qsoSnapshots'][0]['myCity'] is None,
              'historical card edits retain missing facts without fabrication')
        before = get_card(owner, 'historicalCard')
        for invalid in ({'mode': 'INVALID-M305'}, {'freq': '-1'},
                        {'details': {'cqz': '41'}}, {'qsoDate': '2026-02-30'}):
            call('PUT', base() + '/cards/' + card['cardId'],
                 edit_body({**before['qsoSnapshots'][0], 'version': before['version']},
                           confirmIncomplete=True, **invalid),
                 owner, (400,), 'reject invalid supplied historical card field')
        check(get_card(owner, 'historicalCard') == before, 'invalid historical edits write no card change')
        check(get_qso(owner, 'historical') == historical, 'historical card editing never writes back to QSO')
        normal = get_card(owner, 'manualCard')
        call('PUT', base() + '/cards/' + normal['cardId'],
             edit_body({**normal['qsoSnapshots'][0], 'version': normal['version']}, band=None, freq=None),
             owner, (400,), 'normal-source incomplete card edit requires explicit confirmation')
        check(get_card(owner, 'manualCard') == SAVED['manualCard'], 'invalid normal card edit changes no content')
        SAVED['historicalCardEdited'] = before
        SAVED['stockAfterBoth'] = stock(owner)
        check(SAVED['stockAfterBoth'] == inventory_before_edit, 'card content editing leaves inventory object unchanged')
        check(SAVED['stockAfterBoth']['occupied'] == 2 and SAVED['stockAfterBoth']['available'] == 3,
              'card read and edits preserve exactly two occupied stock items')
        SAVED['phase'] = 3
        save()

    STEP = 'reliable source merge and selected fill preserve cards'
    if SAVED['phase'] < 4:
        done, entry = import_source(owner, 'mergedImport', with_qth=True)
        check(done['counts'].get('MERGED') == 1 and entry['qsoId'] == SAVED['historical']['qsoId'],
              'same reliable source ID merges into original QSO')
        check(get_qso(owner, 'historical')['qth'] == 'Source park', 'source merge fills QSO location')
        if 'fill' not in SAVED:
            SAVED['fill'] = call('POST', base() + '/qso-fills',
                                  {'requestId': request_id('fill'),
                                   'scope': {'kind': 'SELECTED', 'qsoIds': [entry['qsoId']]},
                                   'fields': {'myCity': 'Filled city'},
                                   'evidence': 'M305 synthetic fill', 'confirmFrequencyConflict': False},
                                  owner, label='preview selected historical fill')
            save()
        task = call('GET', base() + '/qso-fills/' + SAVED['fill']['id'], user=owner,
                    label='read selected fill progress')
        if task['state'] == 'DRAFT':
            importing.fill_confirm(owner, SAVED['instance']['callsignId'], task, 'M305')
        else:
            importing.wait_task(owner, base() + '/qso-fills/' + task['id'], 'M305 fill')
        check(get_qso(owner, 'historical')['myCity'] == 'Filled city', 'selected fill changes only empty QSO fact')
        check(get_card(owner, 'historicalCard') == SAVED['historicalCardEdited']
              and get_card(owner, 'manualCard') == SAVED['manualCard'],
              'both cards remain identical after source merge and fill')
        check(stock(owner) == SAVED['stockAfterBoth'], 'merge and fill preserve derived inventory')
        SAVED['phase'] = 4
        save()

    STEP = 'controlled export, temporary correction and production independence'
    if SAVED['phase'] < 5:
        before = snapshot(owner)
        export(owner, 'ADI')
        export(owner, 'ADX')
        export(owner, 'ADI', correction=True)
        check(snapshot(owner) == before, 'reads, previews, ADI/ADX downloads and corrections change no business facts')
        SAVED['sourcesBeforeProduction'] = before['sources']
        card = get_card(owner, 'historicalCard')
        if card['stage'] == 'CREATION':
            card = call('POST', base() + '/cards/' + card['cardId'] + '/complete',
                        {'version': card['version'], 'method': 'HANDWRITTEN'}, owner,
                        label='complete manual production')
        check(card['stage'] == 'MADE' and card['production'] is not None,
              'explicit manual completion records production')
        after = snapshot(owner)
        check(after['qsos'] == before['qsos'] and after['sources'] == before['sources'],
              'manual card production preserves QSO and all external source confirmations')
        check(after['stock'] == SAVED['stockAfterBoth'], 'manual completion does not consume another stock item')
        export(owner, 'ADI')
        export(owner, 'ADX')
        check(snapshot(owner) == after, 'exports after production still change no business facts')
        SAVED['phase'] = 5
        save()

    STEP = 'permissions, audits and frozen business readback'
    if SAVED['phase'] < 6:
        foreign = API + '/instances/' + SAVED['otherInstance']['callsignId']
        qid, cid = SAVED['historical']['qsoId'], SAVED['historicalCard']['cardId']
        before = snapshot(owner)
        for user, label in ((users['operator'], 'unshared operator'), (None, 'anonymous')):
            statuses = (401, 403, 404) if user is None else (403, 404)
            call('GET', base() + '/cards/' + cid, user=user, statuses=statuses,
                 label=label + ' cannot read card content')
            call('GET', base() + '/qsos/' + qid, user=user, statuses=statuses,
                 label=label + ' cannot read source QSO')
            current = before['cards']['historicalCard']
            call('PUT', base() + '/cards/' + cid,
                 edit_body({**current['qsoSnapshots'][0], 'version': current['version']}, qth='Denied'),
                 user, statuses, label + ' cannot edit card')
            call('POST', base() + '/exports/preview',
                 {'scope': 'SELECTED', 'qsoIds': [qid], 'format': 'ADI',
                  'filters': {'deleted': False}, 'versions': [], 'corrections': [],
                  'acknowledgeOmissions': True}, user, statuses, label + ' cannot preview export')
        call('GET', foreign + '/cards/' + cid, user=owner, statuses=(404,),
             label='cross-instance card content is refused')
        call('GET', foreign + '/qsos/' + qid, user=owner, statuses=(404,),
             label='cross-instance QSO is refused')
        check(snapshot(owner) == before, 'denied requests preserve all fixture business state')
        today = datetime.now(timezone.utc).date().isoformat()
        for resource, actions in (('Card', {'READ_CONTENT'}),
                                  ('QsoExport', {'PREVIEW_QSO_EXPORT', 'DOWNLOAD_QSO_EXPORT'})):
            audits = call('GET', base() + '/audit?' + urlencode(
                {'from': today, 'to': today, 'resource': resource, 'page': 1, 'size': 100}),
                user=owner, label='query persisted ' + resource + ' important-read audit')
            check(actions.issubset({item['action'] for item in audits['items']}),
                  resource + ' important reads have persisted audit events')
        SAVED['snapshot'] = snapshot(owner)
        SAVED['complete'] = True
        SAVED['phase'] = 6
        save()
        check(True, 'final business state frozen for ordinary-package actual restart readback')


def without_withdrawn_flag(value):
    """Copy only for comparison; the persisted historical baseline stays intact."""
    result = json.loads(json.dumps(value))
    for card in result['cards'].values():
        for qso in card['qsoSnapshots']:
            qso.pop('historicalSource', None)
    return result


def readback(admin, users, resume):
    global SAVED, STEP
    STEP = 'read frozen M3-05 business state after actual restart'
    SAVED = read(FIXTURE)
    assert SAVED['base'] == BASE and SAVED['complete'], 'readback requires completed smoke fixture'
    expected = without_withdrawn_flag(SAVED['snapshot'])
    actual = snapshot(users['owner'])
    check(all('historicalSource' not in qso for card in actual['cards'].values()
              for qso in card['qsoSnapshots']), 'current card API omits withdrawn historicalSource field')
    check(True, 'comparison ignores only withdrawn historicalSource; frozen baseline is not rewritten')
    for name in expected:
        check(actual[name] == expected[name], 'actual restart preserves frozen ' + name)
    export(users['owner'], 'ADI')
    export(users['owner'], 'ADX')
    check(snapshot(users['owner']) == expected, 'ordinary-package export leaves frozen business state intact')


def rules_snapshot(owner):
    return {'qso': get_qso(owner, 'manual'), 'card': get_card(owner, 'manualCard'), 'stock': stock(owner)}


def rules(admin, users, resume):
    global SAVED, STEP
    owner = users['owner']
    if FIXTURE.exists():
        SAVED = read(FIXTURE)
        assert SAVED['base'] == BASE and SAVED.get('contract') == 'confirmed-incomplete-edits'
        assert not SAVED['complete'], 'completed rules fixture is frozen; use rules-readback'
        assert resume, 'partial rules fixture exists; use rules --resume after reviewing failure'
    else:
        assert not resume, 'no partial rules fixture to resume'
        SAVED = {'base': BASE, 'contract': 'confirmed-incomplete-edits',
                 'complete': False, 'phase': 0, 'requests': {}}
        save()

    STEP = 'new isolated instance with normal complete QSO and card'
    if SAVED['phase'] < 1:
        first = create_once('instance', API + '/instances', {'callsign': 'BI1M305'}, owner)
        design = create_once('design', base() + '/carddesigns', {'name': 'M305 confirmed edits'}, owner)
        batch = create_once('stock', base() + '/cardbatches',
                            {'cardDesignId': design['cardDesignId'], 'name': 'M305 rules stock',
                             'totalQuantity': 3, 'initialAvailable': 3}, owner)
        manual = create_once('manual', base() + '/qsos',
                             {'activityId': first['defaultActivity']['activityId'],
                              'qsoDate': '2026-10-23', 'timeOn': '14:15',
                              'stationCallsign': 'BI1M305', 'call': 'BG4M305', 'mode': 'SSB',
                              'band': '20m', 'freq': '14.25', 'myCity': 'Synthetic city',
                              'qth': 'Synthetic park', 'details': {'comment': 'M305 rules normal QSO'}}, owner)
        card = create_once('manualCard', base() + '/cards',
                           {'batchId': batch['batchId'], 'qsoIds': [manual['qsoId']]}, owner)
        check(manual.get('importOrigin') is None, 'rules fixture starts with normal manual QSO provenance')
        check('historicalSource' not in card['qsoSnapshots'][0], 'normal card API has no withdrawn source flag')
        SAVED['beforeRules'] = rules_snapshot(owner)
        check(SAVED['beforeRules']['stock']['occupied'] == 1
              and SAVED['beforeRules']['stock']['available'] == 2, 'rules fixture reserves exactly one card')
        SAVED['phase'] = 1
        save()

    # Clear every editable fact, including details; identity/activity/provenance
    # remain maintained by the server. This exercises unknowns without defaults.
    missing = {name: None for name in EDIT_FIELDS}
    for kind, phase, source_name in (('QSO', 2, 'manual'), ('Card', 3, 'manualCard')):
        STEP = kind + ' incomplete edit confirmation and supplied-field validation'
        if SAVED['phase'] >= phase:
            continue
        is_card = kind == 'Card'
        current = get_card(owner, source_name) if is_card else get_qso(owner, source_name)
        untouched = get_qso(owner, 'manual') if is_card else get_card(owner, 'manualCard')
        value = {**current['qsoSnapshots'][0], 'version': current['version']} if is_card else current
        path = base() + ('/cards/' + current['cardId'] if is_card else '/qsos/' + current['qsoId'])
        incomplete = edit_body(value, **missing)
        for confirmation, label in (({}, 'omitted'), ({'confirmIncomplete': False}, 'false'),
                                    ({'confirmIncomplete': None}, 'null')):
            call('PUT', path, {**incomplete, **confirmation}, owner, (400,),
                 kind + ' incomplete edit rejects confirmation ' + label)
        reread = get_card(owner, source_name) if is_card else get_qso(owner, source_name)
        check(reread == current, kind + ' unconfirmed edits write no state or version changes')
        for invalid in ({'mode': 'INVALID-M305'}, {'freq': '-1'},
                        {'qsoDate': '2026-02-30'}, {'details': {'cqz': '41'}}):
            call('PUT', path, {**incomplete, **invalid, 'confirmIncomplete': True}, owner, (400,),
                 kind + ' confirmation cannot bypass supplied-field validation')
        reread = get_card(owner, source_name) if is_card else get_qso(owner, source_name)
        check(reread == current, kind + ' invalid confirmed edits leave object unchanged')
        changed = call('PUT', path, {**incomplete, 'confirmIncomplete': True}, owner,
                       label=kind + ' explicit confirmation saves incomplete facts')
        facts = changed['qsoSnapshots'][0] if is_card else changed
        check(all(facts.get(name) is None for name in EDIT_FIELDS),
              kind + ' confirmed edit preserves missing facts without invented defaults')
        if is_card:
            original = SAVED['beforeRules']['card']
            stable = ('cardId', 'callsignId', 'cardDesignId', 'batchId', 'designName', 'stage',
                      'released', 'deleted', 'currentQsoIds', 'createdBy', 'createdAt',
                      'image', 'production', 'returnHistory')
            check(all(changed.get(name) == original.get(name) for name in stable),
                  'incomplete card edit preserves associations, creation and workflow metadata')
            check(all(facts.get(name) == original['qsoSnapshots'][0].get(name)
                      for name in ('qsoId', 'activityId', 'activityName')),
                  'incomplete card edit preserves original QSO and activity identity')
            check('historicalSource' not in facts, 'confirmed incomplete card does not introduce withdrawn flag')
            check(get_qso(owner, 'manual') == untouched, 'confirmed card edit never writes back to QSO')
        else:
            original = SAVED['beforeRules']['qso']
            stable = ('qsoId', 'callsignId', 'activityId', 'importOrigin', 'createdBy', 'createdAt', 'deleted')
            check(all(changed.get(name) == original.get(name) for name in stable),
                  'incomplete QSO edit preserves original source and activity metadata')
            check(get_card(owner, 'manualCard') == untouched, 'confirmed incomplete QSO edit preserves old card')
        check(stock(owner) == SAVED['beforeRules']['stock'], kind + ' edits preserve exact inventory object')
        SAVED['phase'] = phase
        save()

    STEP = 'new QSO completeness remains mandatory and rules snapshot is frozen'
    if SAVED['phase'] < 4:
        before = rules_snapshot(owner)
        before_list = call('GET', base() + '/qsos?page=1&size=20', user=owner,
                           label='read QSO list before invalid new records')
        for confirmation, label in (({}, 'omitted'), ({'confirmIncomplete': True}, 'true')):
            call('POST', base() + '/qsos',
                 {**missing, 'activityId': SAVED['instance']['defaultActivity']['activityId'],
                  'requestId': request_id('invalidNew-' + label), **confirmation}, owner, (400,),
                 'NEW incomplete QSO rejected even with confirmation ' + label)
        after_list = call('GET', base() + '/qsos?page=1&size=20', user=owner,
                          label='read QSO list after invalid new records')
        check(after_list == before_list, 'invalid NEW requests create no QSO records')
        check(rules_snapshot(owner) == before, 'invalid NEW requests preserve QSO, card and inventory')
        SAVED['snapshot'] = before
        SAVED['complete'] = True
        SAVED['phase'] = 4
        save()
        check(True, 'confirmed-edit rules frozen separately from original M3-05 fixture')


def rules_readback(admin, users, resume):
    global SAVED, STEP
    STEP = 'confirmed incomplete edits survive ordinary-package actual restart'
    SAVED = read(FIXTURE)
    assert SAVED['base'] == BASE and SAVED['complete']
    assert SAVED['contract'] == 'confirmed-incomplete-edits'
    actual = rules_snapshot(users['owner'])
    for name in SAVED['snapshot']:
        check(actual[name] == SAVED['snapshot'][name], 'actual restart preserves confirmed incomplete ' + name)
    check('historicalSource' not in actual['card']['qsoSnapshots'][0],
          'restarted card API still omits withdrawn source flag')


def main():
    global FIXTURE
    sys.stdout.reconfigure(encoding='utf-8')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=('smoke', 'readback', 'rules', 'rules-readback'))
    parser.add_argument('--resume', action='store_true', help='resume the saved incomplete smoke or rules phase')
    args = parser.parse_args()
    if args.mode.startswith('rules'):
        FIXTURE = ROOT / '.dev/m3-05-rules-fixture.json'
    passed = False
    try:
        state, source = read(STATE), read(ROOT / '.dev/m2-03-fixture.json')
        assert state['base'] == source['base'] == BASE == 'http://127.0.0.1:8091'
        assert args.mode in ('smoke', 'rules') or not args.resume, '--resume applies only to smoke or rules'
        globals()[args.mode.replace('-', '_')](state['admin'], source['users'], args.resume)
        passed = True
    except Exception as error:
        if SAVED is not None and not SAVED.get('complete'):
            SAVED['failure'] = {'step': STEP, 'type': type(error).__name__, 'message': str(error)}
            save()
        print('FAIL:', args.mode, type(error).__name__, '(private details in M3-05 fixture)', flush=True)
    finally:
        now = datetime.now(timezone.utc)
        report = {'target': 'isolated Halo 8091', 'recordedAt': now.isoformat(), 'mode': args.mode,
                  'step': STEP, 'passed': passed, 'checkCount': len(CHECKS),
                  'passedCheckCount': sum(item['passed'] for item in CHECKS), 'checks': CHECKS}
        if args.mode == 'readback':
            report['comparison'] = 'Only withdrawn cards.qsoSnapshots.historicalSource ignored; frozen baseline not rewritten'
        path = ROOT / f'docs/delivery/evidence/m3-05-http-{args.mode}.json'
        # Preserve the initial run (including its first failure); all subsequent
        # attempts get separate timestamped records instead of erasing history.
        if path.exists():
            path = path.with_name(path.stem + '-' + now.strftime('%Y%m%dT%H%M%S%fZ') + '.json')
        write_json(path, report)
    if not passed:
        raise SystemExit(1)


if __name__ == '__main__':
    main()
