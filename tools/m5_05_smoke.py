"""Bounded M5-05 shared-flow verification and read-only recovery comparison.

Usage: python tools/m5_05_smoke.py smoke --run verified
       python tools/m5_05_smoke.py readback --run verified --base http://127.0.0.1:8092
Smoke writes only a new BI1M505 instance on 8091. Readback preserves the complete
source fixture and permits only GET and anonymous receipt/view POST. Complete
responses, confirmation tokens and fixture identities remain in ignored .dev.
"""

import argparse
from contextlib import redirect_stdout
from copy import deepcopy
from datetime import datetime, timezone
import hashlib
import io
import json
from pathlib import Path
import re
import sys
from urllib.parse import urlencode, urlsplit
from urllib.request import urlopen
import uuid

from m0_smoke import API, BASE, ROOT, STATE, STORE, request
from m1_02_smoke import png_fixture, upload_fixture
from m5_03_smoke import write_json


PUBLIC = '/apis/api.qsl.halo.run/v1alpha1/receipt'
ORIGINS = (BASE, 'http://127.0.0.1:8092')
IDS = {'carddesigns': 'cardDesignId', 'cardbatches': 'batchId', 'cards': 'cardId', 'qsos': 'qsoId',
       'eyeball-exchanges': 'id', 'received-items': 'id', 'parcels': 'parcelId'}
RAW = {'carddesigns': 'carddesigns', 'cardbatches': 'cardbatches', 'cards': 'cards', 'qsos': 'qsos',
       'eyeball-exchanges': 'eyeballexchanges', 'received-items': 'receiveditems', 'parcels': 'parcels'}
READ_ACTIONS = {'READ_CONTENT', 'READ_CONTACT', 'READ_RECEIPT', 'READ_RECEIPT_LINK'}


def token():
    return str(uuid.uuid4())


class Fixture:
    def __init__(self, mode, run, read_base, fixture_path=None):
        assert mode in ('smoke', 'readback') and re.fullmatch('[a-z0-9-]+', run)
        assert read_base in ORIGINS and (mode == 'readback' or read_base == BASE)
        self.mode, self.run, self.read_base = mode, run, read_base
        assert fixture_path is None or mode == 'readback', 'alternate fixture is only permitted for read-only comparison'
        self.file = Path(fixture_path).resolve() if fixture_path else ROOT / '.dev' / f'm5-05-{run}-fixture.json'
        self.checks, self.trace, self.step = [], [], 'load isolated M505 fixture'
        state, source = self.read(STATE), self.read(ROOT / '.dev/m2-03-fixture.json')
        assert state['base'] == source['base'] == BASE == 'http://127.0.0.1:8091'
        self.owner, self.admin = source['users']['owner'], state['admin']
        if mode == 'smoke':
            assert not self.file.exists(), 'cannot reuse a previous fixture'
            self.saved = {'base': BASE, 'complete': False, 'scopes': [], 'resources': {}, 'targets': [],
                          'rawTargets': [], 'attachments': {}, 'auditDates': [datetime.now(timezone.utc).date().isoformat()],
                          'publicReceipts': []}
            self.save()
        else:
            self.saved = self.read(self.file)
            assert self.saved['base'] == BASE and self.saved['complete']
        self.original_bytes = self.file.read_bytes()

    @staticmethod
    def read(path):
        return json.loads(path.read_text(encoding='utf-8'))

    def save(self):
        assert self.mode == 'smoke', 'source fixture is immutable during readback'
        write_json(self.file, self.saved)

    def path(self, resource=None, object_id=None):
        base = API + '/instances/' + self.saved['scopes'][0]
        return base + ('/' + resource if resource else '') + ('/' + object_id if object_id else '')

    def check(self, value, label):
        self.checks.append({'check': label, 'passed': bool(value)})
        assert value, label
        print('PASS:', label, flush=True)

    def call(self, method, target, body=None, statuses=(200,), label='M505 HTTP', public=False, admin=False):
        assert target.startswith('/') and not target.startswith('//')
        own = bool(self.saved['scopes']) and target.startswith(self.path() + '/')
        creating = method == 'POST' and target == API + '/instances' and body and body.get('callsign') == 'BI1M505'
        public_read = public and method == 'POST' and target == PUBLIC + '/view'
        public_write = public and method == 'POST' and target == PUBLIC + '/confirm'
        if public:
            assert public_read or public_write
            assert any(all(body.get(key) == row['body'][key] for key in ('parcelId', 'groupId', 'token'))
                       for row in self.saved['publicReceipts']), 'public capability must belong to this fixture'
        if self.mode == 'readback':
            assert (method == 'GET' and body is None) or public_read, 'readback refused a business mutation'
        elif method != 'GET':
            assert own or creating or public_write or public_read, 'write outside the dedicated M505 fixture refused'
        with redirect_stdout(io.StringIO()):
            status, value = request(method, target, body, user=None if public else self.admin if admin else self.owner,
                                     base=self.read_base)
        self.trace.append({'method': method, 'path': target, 'request': body, 'status': status,
                           'response': value, 'label': label})
        self.checks.append({'check': label, 'status': status, 'passed': status in statuses})
        assert status in statuses, label + ': unexpected HTTP ' + str(status)
        print('PASS:', label, flush=True)
        return value

    def remember(self, resource, value):
        object_id = value[IDS[resource]]
        self.saved['resources'].setdefault(resource, []).append(object_id)
        self.saved['targets'].append(self.path(resource, object_id))
        self.saved['rawTargets'].append(STORE + '/' + RAW[resource] + '/' + object_id)
        self.save()
        return value

    def create(self, resource, **body):
        value = self.call('POST', self.path(resource), {'requestId': token(), **body}, (201,), 'create M505 ' + resource)
        return self.remember(resource, value)

    def get(self, resource, object_id):
        return self.call('GET', self.path(resource, object_id), label='read complete M505 ' + resource)

    def compare(self, actual, expected, label):
        same = json.dumps(self.canonical(actual), sort_keys=True, ensure_ascii=False) == json.dumps(
            self.canonical(expected), sort_keys=True, ensure_ascii=False)
        self.check(same, label)

    def canonical(self, value):
        known_paths = {row['path'] for row in self.saved['attachments'].values()}
        if isinstance(value, list):
            return [self.canonical(row) for row in value]
        if not isinstance(value, dict):
            return value
        result = {}
        for key, child in value.items():
            if key == 'url' and isinstance(child, str) and urlsplit(child).path in known_paths:
                parsed = urlsplit(child)
                assert parsed.hostname in (None, 'localhost', '127.0.0.1') and parsed.port in (None, 8091, 8092)
                assert parsed.scheme in ('', 'http') and not parsed.query and not parsed.fragment
                result[key] = parsed.path
            else:
                result[key] = self.canonical(child)
        return result

    def audits(self, object_id):
        rows, page = [], 1
        while True:
            value = self.call('GET', self.path('audit') + '?' + urlencode({'from': min(self.saved['auditDates']),
                'to': datetime.now(timezone.utc).date().isoformat(), 'objectId': object_id, 'page': page, 'size': 100}),
                label='read instance-scoped M505 audit')
            rows.extend(value['items'])
            if page * 100 >= value['total']:
                break
            page += 1
        self.check(all(row['objectId'] == object_id for row in rows) and len(rows) == len({row['id'] for row in rows}),
                   'audit identities are unique and belong only to the selected object')
        return [row for row in rows if row['action'] != 'READ_CONTENT']

    def images(self):
        for row in self.saved['attachments'].values():
            assert row['path'].startswith('/upload/') and not row['path'].startswith('//')
            with urlopen(self.read_base + row['path'], timeout=30) as response:
                self.check(response.status == 200, 'original fixture attachment remains readable on the selected origin')
                digest = hashlib.sha256(response.read()).hexdigest()
            self.check(digest == row['hash'], 'fixture attachment retains exact original bytes')

    def freeze(self):
        self.saved['snapshot'] = {target: self.call('GET', target, label='freeze complete M505 business response')
                                  for target in self.saved['targets']}
        ids = [object_id for values in self.saved['resources'].values() for object_id in values]
        self.saved['audits'] = {object_id: self.audits(object_id) for object_id in ids}
        self.images()
        self.saved['complete'] = True
        self.save()

    def readback(self):
        self.step = 'read all frozen M505 resources on the selected recovery origin'
        plugin = self.call('GET', '/apis/plugin.halo.run/v1alpha1/plugins/qsl-management', admin=True,
                           label='read recovery package version')
        self.check(plugin['spec']['version'] == self.saved['pluginVersion'] and plugin['status']['phase'] == 'STARTED',
                   'the same verified package is started on the selected readback origin')
        for target, before in self.saved['snapshot'].items():
            self.compare(self.call('GET', target, label='read frozen M505 business response'), before,
                         'all frozen facts, versions, stock, numbering and relationships survive recovery')
        for object_id, before in self.saved['audits'].items():
            current = {row['id']: row for row in self.audits(object_id)}
            original = {row['id']: row for row in before}
            self.compare({key: current.get(key) for key in original}, original,
                         'all original audits retain exact identity, actor, UTC time and content')
            self.check(all(row['action'] in READ_ACTIONS and row['changes'] == []
                           for key, row in current.items() if key not in original),
                       'only recognized read audits may be appended during readback, with no new business actions')
        for receipt in self.saved['publicReceipts']:
            self.compare(self.call('POST', PUBLIC + '/view', receipt['body'], label='read frozen anonymous receipt', public=True),
                         receipt['confirmed'], 'original public capability, confirmation time and allowed summary survive recovery')
        self.images()
        self.check(self.file.read_bytes() == self.original_bytes, 'source 8091 fixture bytes remain unchanged during recovery readback')

    def finish(self, passed, error=None):
        if error:
            self.checks.append({'check': 'failure during ' + self.step, 'passed': False, 'errorType': type(error).__name__})
            if self.mode == 'smoke':
                self.saved['failure'] = {'step': self.step, 'type': type(error).__name__, 'message': str(error)}
                self.save()
            print('FAIL:', self.step, type(error).__name__, flush=True)
        stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
        port = urlsplit(self.read_base).port
        write_json(ROOT / '.dev' / f'm5-05-{self.run}-{self.mode}-{port}-{stamp}.json',
                   {'passed': passed, 'readBase': self.read_base, 'trace': self.trace})
        path = ROOT / 'docs/delivery/evidence' / f'm5-05-http-{self.mode}-{self.run}-{port}.json'
        if path.exists():
            path = path.with_name(path.stem + '-' + stamp + '.json')
        write_json(path, {'mode': self.mode, 'readBase': self.read_base, 'passed': passed,
                          'checkCount': len(self.checks), 'passedCheckCount': sum(row['passed'] for row in self.checks),
                          'checks': self.checks})


def upload(f, color):
    assert f.mode == 'smoke' and f.read_base == BASE
    data = png_fixture(*color)
    with redirect_stdout(io.StringIO()):
        image = upload_fixture(f.owner, data, 'image/png', 'png')
    name = image['metadata']['name']
    f.saved['attachments'][name] = {'path': urlsplit(image['status']['permalink']).path,
                                   'hash': hashlib.sha256(data).hexdigest()}
    f.save()
    return name


def stock(f, qsl, online, offline, label):
    value = f.get('cardbatches', f.saved['batch']['batchId'])
    f.check(tuple(value[key] for key in ('totalQuantity', 'initialAvailable', 'occupied', 'qslOccupied',
            'onlineEyeballOccupied', 'offlineEyeballOccupied', 'available', 'anomaly'))
            == (200, 180, qsl + online + offline, qsl, online, offline, 180 - qsl - online - offline, False), label)
    return value


def action(f, card, name):
    body = {'version': card['version']}
    if name == 'complete':
        body['method'] = 'HANDWRITTEN'
    if name.startswith('return'):
        body['requestId'] = token()
    return f.call('POST', f.path('cards', card['cardId']) + '/' + name, body, label='M505 Card lifecycle ' + name)


def eye_fields(call, time='12:34'):
    return {'stationCallsign': 'BI1M505/P', 'call': call, 'exchangeDate': '2026-10-28', 'exchangeTime': time,
            'location': 'M505实际交换地点', 'message': '独立中文眼球卡面留言'}


def offline(own='NOT_GIVEN', partner='NOT_GIVEN', occasion='M505部分面交场合'):
    return {'occasion': occasion, 'ownGiving': own, 'partnerGiving': partner, 'note': '后台历史声明不由实物和面交改写'}


def create_eye(f, exchange):
    value = f.call('POST', f.path('eyeball-cards'), {'requestId': token(), 'batchId': f.saved['batch']['batchId'],
                   'exchangeId': exchange['id'], 'exchangeVersion': exchange['version'],
                   'designVersion': f.saved['design']['version'], 'batchVersion': f.saved['batch']['version']},
                   (201,), 'create M505 concrete eye Card')
    return f.remember('cards', value)


def connect(f, item, card, reason=None):
    value = f.call('POST', f.path('received-items', item['id']) + '/card-links',
                   {'requestId': token(), 'cardId': card['cardId'], 'cardVersion': card['version'],
                    'receivedVersion': item['version'], 'reason': reason}, label='manually associate M505 physical receipt')
    f.check(value['current'], 'manual association creates exactly the intended current relationship')
    return f.get('cards', card['cardId'])


def handover(f, card, status, date=None, time=None):
    return f.call('POST', f.path('cards', card['cardId']) + '/handover', {'version': card['version'],
                  'status': status, 'date': date, 'time': time}, label='record M505 explicit per-Card handover fact')


def postal(f, card):
    parcel = f.create('parcels', cardId=card['cardId'], cardVersion=card['version'],
                      recipientCallsign='BG4M505' if card['type'] == 'QSL' else 'JA1M505',
                      recipient='M505最终收件人', address='M505人工核对完整寄送地址', country=None, postalCode=None,
                      phone=None, email=None)
    stock(f, 10, 5, 5, 'single-Card packing does not occupy another physical card')
    target = f.path('parcels', parcel['parcelId'])
    parcel = f.call('POST', target + '/dispatch', {'version': parcel['version'], 'method': 'POST',
                    'trackingNumber': None}, label='record M505 actual postal dispatch')
    stock(f, 10, 5, 5, 'actual dispatch keeps the same shared physical occupancy')
    link = f.call('GET', target + '/receipt-link', label='read isolated M505 receipt capability privately')
    parcel_id, group_id, receipt_token = link['path'].split('#', 1)[1].split('/')
    row = {'body': {'parcelId': parcel_id, 'groupId': group_id, 'token': receipt_token}}
    f.saved['publicReceipts'].append(row)
    f.save()
    view = f.call('POST', PUBLIC + '/view', row['body'], label='read M505 anonymous minimal receipt', public=True)
    f.check(set(view) == {'senderCallsign', 'recipientCallsign', 'cards', 'confirmedAt'} and len(view['cards']) == 1
            and set(view['cards'][0]) == {'cardId', 'qsos', 'type', 'exchangeDate', 'exchangeTime'}
            and view['cards'][0]['type'] == card['type'], 'public confirmation exposes only the established minimal Card summary')
    confirmed = f.call('POST', PUBLIC + '/confirm', {**row['body'], 'acknowledgement': 'ALL_RECEIVED'},
                       label='explicitly confirm the M505 final recipient group', public=True)
    f.check(confirmed['confirmedAt'] is not None, 'only explicit acknowledgement records final recipient receipt')
    row['confirmed'] = confirmed
    f.save()
    stock(f, 10, 5, 5, 'final recipient confirmation does not consume or free physical stock')


def smoke(f, expected_version):
    f.step = 'one isolated instance and the exact AC12 shared batch baseline'
    plugin = f.call('GET', '/apis/plugin.halo.run/v1alpha1/plugins/qsl-management', admin=True,
                    label='read current ordinary package version')
    f.check(plugin['spec']['version'] == expected_version and plugin['status']['phase'] == 'STARTED',
            'expected ordinary package is ready on isolated 8091')
    f.saved['pluginVersion'] = expected_version
    instance = f.call('POST', API + '/instances', {'requestId': token(), 'callsign': 'BI1M505'},
                      (201,), 'create dedicated BI1M505 instance')
    f.saved['instance'] = instance
    f.saved['scopes'].append(instance['callsignId'])
    f.saved['rawTargets'].extend([STORE + '/callsigninstances/' + instance['callsignId'],
                                  STORE + '/activities/' + instance['defaultActivity']['activityId']])
    f.save()
    card_image, front, back = [upload(f, color) for color in ((30, 90, 160), (40, 150, 75), (160, 70, 35))]
    f.saved['design'] = f.create('carddesigns', name='M505唯一兼用卡款', purpose='BOTH', qsoCapacity=1,
                                 enabled=True, designVersion='1', imageAttachmentName=card_image)
    f.saved['batch'] = f.create('cardbatches', cardDesignId=f.saved['design']['cardDesignId'], name='M505 AC12 200/180',
                                totalQuantity=200, initialAvailable=180, enabled=True)
    stock(f, 0, 0, 0, 'one common batch begins at total 200 and usable 180 without physical Card occupancy')
    qsos = [f.create('qsos', activityId=instance['defaultActivity']['activityId'], qsoDate='2026-10-28',
                     timeOn=f'10:{index:02d}', stationCallsign='BI1M505/P', call='BG4M505/P', mode='SSB',
                     band='20m', freq='14.250', myCity='我方中文原文', qth='对方中文原文' + str(index)) for index in range(10)]
    f.saved['originalQsos'] = {value['qsoId']: deepcopy(value) for value in qsos}
    f.saved['originalQsoPage'] = f.call('GET', f.path('qsos') + '?size=100', label='freeze original ten QSO facts and versions')

    f.step = 'registrations and four independent received objects before issuing physical cards'
    online = f.create('eyeball-exchanges', source='只发未收M505', fields=eye_fields('JA1M505', '11:12'))
    local = f.create('eyeball-exchanges', source=None, fields=eye_fields('BG4M505/P'), kind='OFFLINE', offline=offline())
    unknown = f.create('eyeball-exchanges', source=None, fields=eye_fields('JA1HIST'), kind='OFFLINE',
                       offline=offline(None, None, 'M505仅历史未知，无具体Card'))
    f.check(unknown['offline']['ownGiving'] == unknown['offline']['partnerGiving'] == 'UNKNOWN',
            'missing historical giving facts remain independently UNKNOWN without creating any physical card')
    received = [f.create('received-items', fields={'kind': kind, 'call': call, 'receivedDate': '2026-10-28',
                 'name': '独立纪念物' if kind == 'OTHER' else None, 'note': '内部中文收到原文' + str(index)},
                 images=[{'attachmentName': front, 'side': 'FRONT', 'purpose': '原始正面'}] if index == 1 else [])
                 for index, (kind, call) in enumerate((('QSL', 'JA1RECV'), ('QSL', 'BG4M505/P'),
                                                      ('EYEBALL', 'BG4M505/P'), ('OTHER', None)))]
    f.check([value['number'] for value in received] == ['R-000001', 'R-000002', 'R-000003', 'R-000004']
            and len({value['id'] for value in received}) == 4,
            'two received QSL cards, one eye card and one souvenir have four independent stable sequential records')
    received[1] = f.call('PUT', f.path('received-items', received[1]['id']), {'version': received[1]['version'],
                     'fields': received[1]['fields'], 'images': [{'attachmentName': back, 'side': 'BACK', 'purpose': '当前背面'}]},
                     label='replace selected received image while retaining the historical original reference')
    f.check(received[1]['imageHistory'][0]['reference']['attachmentName'] == front,
            'removing the original received image preserves its historical file reference')
    stock(f, 0, 0, 0, 'QSO, exchange declarations, four received items and image history consume no physical stock')
    f.compare(f.get('eyeball-exchanges', local['id']), local, 'actual received eye card does not rewrite either historical giving declaration')
    f.saved['originalExchanges'] = {value['id']: deepcopy(value) for value in (online, local, unknown)}
    f.saved['originalReceived'] = {value['id']: deepcopy(value) for value in received}

    f.step = 'exact AC12 QSL ten plus online five plus offline five share one Card design and batch'
    qsl = [f.create('cards', batchId=f.saved['batch']['batchId'], qsoIds=[qso['qsoId']]) for qso in qsos]
    stock(f, 10, 0, 0, 'ten QSL cards occupy ten shared units with usable 170')
    online_cards = [create_eye(f, online) for _ in range(5)]
    stock(f, 10, 5, 0, 'five online eye cards share the batch with QSL and leave usable 165')
    local_cards = [create_eye(f, local) for _ in range(5)]
    stock(f, 10, 5, 5, 'AC12 exact 10 QSL plus 5 online plus 5 offline occupies 20 and leaves usable 160')
    f.check(all(card['batchId'] == f.saved['batch']['batchId'] and card['cardDesignId'] == f.saved['design']['cardDesignId']
                for card in qsl + online_cards + local_cards), 'all twenty physical Cards use the same compatible Card design and original batch')
    qsl[8] = connect(f, received[1], qsl[8])
    qsl[8] = connect(f, received[3], qsl[8], '同一来件纪念物关联本次QSL，完整呼号未知，已人工核对')
    local_cards[0] = connect(f, received[2], local_cards[0])
    stock(f, 10, 5, 5, 'three manual relationships including two receipts on one Card do not occupy additional units')
    for card in (qsl[8], local_cards[0]):
        f.saved['targets'].append(f.path('cards', card['cardId']) + '/received-links')
    for item in received:
        f.saved['targets'].append(f.path('received-items', item['id']) + '/card-links')
    only_received = f.call('GET', f.path('received-items', received[0]['id']) + '/card-links', label='inspect the only-received physical card')
    f.check(only_received['items'] == [], 'only-received QSL remains independently unassociated without manufacturing a reply or QSO')
    f.check(all(item['fields']['call'] != online['fields']['call'] for item in received),
            'issued-only online eye registration has no invented corresponding incoming physical object')

    f.step = 'partial offline handover and unknown facts stay independent of both declarations'
    local_cards[0] = action(f, local_cards[0], 'complete')
    stock(f, 10, 5, 5, 'completing offline production leaves physical occupancy unchanged')
    local_cards[0] = handover(f, local_cards[0], 'HANDED_OVER', '2026-10-28', '13:14:15')
    local_cards[2] = handover(f, local_cards[2], 'UNKNOWN')
    summary_target = f.path('cards/eyeball-summary') + '?' + urlencode({'exchangeId': local['id']})
    summary = f.call('GET', summary_target, label='read partial offline per-Card handover summary')
    f.check(summary == {'exchangeId': local['id'], 'unreleased': 5, 'notHandedOver': 3, 'handedOver': 1, 'unknown': 1, 'released': 0},
            'one of five cards is actually handed over, three are not and one remains unknown')
    f.saved['targets'].append(summary_target)
    history_target = f.path('cards/eyeball-summary') + '?' + urlencode({'exchangeId': unknown['id']})
    f.check(f.call('GET', history_target, label='read historical unknown registration summary')['unreleased'] == 0,
            'history-only UNKNOWN declarations do not fabricate concrete cards or inventory occupancy')
    f.saved['targets'].append(history_target)
    f.compare(f.get('eyeball-exchanges', local['id']), local,
               'actual handover and linked incoming eye card do not overwrite either explicit NOT_GIVEN history declaration')
    stock(f, 10, 5, 5, 'per-Card actual handover and unknown state leave all twenty physical units occupied')

    f.step = 'QSL and online eye share postal production, dispatch and final recipient confirmation'
    qsl[0], online_cards[0] = action(f, qsl[0], 'complete'), action(f, online_cards[0], 'complete')
    stock(f, 10, 5, 5, 'QSL and online production do not allocate another physical unit')
    postal(f, qsl[0])
    postal(f, online_cards[0])

    f.step = 'two legally released QSL cards return only to their original common batch'
    for index in (8, 9):
        qsl[index] = action(f, qsl[index], 'complete')
        qsl[index] = action(f, qsl[index], 'return-to-production')
        qsl[index] = action(f, qsl[index], 'soft-delete')
        qsl[index] = action(f, qsl[index], 'return-to-creation')
    stock(f, 10, 5, 5, 'returning and soft-deleting two QSL cards still leaves the AC12 usable quantity at 160')
    qsl[8] = action(f, qsl[8], 'release')
    stock(f, 9, 5, 5, 'first legal QSL release returns one unit to the original batch and leaves usable 161')
    qsl[9] = action(f, qsl[9], 'release')
    stock(f, 8, 5, 5, 'AC12 two legal QSL releases leave occupied 18 and usable 162 in the same original batch')
    f.check(all(value['released'] and value['deleted'] and value['batchId'] == f.saved['batch']['batchId']
                and value['currentQsoIds'] == [] and len(value['qsoSnapshots']) == 1 for value in qsl[8:]),
            'release preserves original batch and full historical QSO snapshots while ending current ownership')
    for item in (received[1], received[3]):
        history = f.call('GET', f.path('received-items', item['id']) + '/card-links',
                         label='read received relationship history after its shared QSL Card release')
        f.check(len(history['items']) == 1 and not history['items'][0]['current'] and history['items'][0]['released']
                and history['items'][0]['cardId'] == qsl[8]['cardId']
                and history['items'][0]['receivedNumber'] == item['number'],
                'releasing one QSL Card ends both current received links and preserves both numbered histories')
        f.compare(f.get('received-items', item['id']), item,
                   'Card release preserves the original received object, fixed number and all current and historical images')

    f.step = 'cross-module flows never modify QSO facts, giving declarations or incoming-object facts'
    f.compare(f.call('GET', f.path('qsos') + '?size=100', label='read every QSO after all M505 cross-module actions'),
               f.saved['originalQsoPage'], 'all ten original QSO fields, Chinese originals and versions remain exact with no new QSO or confirmation facts')
    for object_id, value in f.saved['originalExchanges'].items():
        f.compare(f.get('eyeball-exchanges', object_id), value, 'original exchange facts and both giving declarations remain unchanged')
    for object_id, value in f.saved['originalReceived'].items():
        f.compare(f.get('received-items', object_id), value, 'received facts, fixed numbers, current images and historical references remain unchanged')
    f.check(f.call('GET', f.path('received-items') + '?size=100', label='read four independent physical receipt summaries')['total'] == 4
            and f.call('GET', f.path('activities'), label='read activities after all M505 flows')['total'] == 1,
            'the full cross-module flow leaves exactly four received objects and only the original default activity')
    retired = f.create('received-items', fields={'kind': 'OTHER', 'call': None, 'receivedDate': '2026-10-28',
                       'name': '恢复续号最高软删除样本', 'note': '独立补充验证，不改变四件原例'}, images=[])
    retired = f.call('POST', f.path('received-items', retired['id']) + '/soft-delete', {'version': retired['version']},
                     label='soft delete the additional highest issued number for cold-recovery continuation')
    f.check(retired['sequence'] == 5 and retired['number'] == 'R-000005' and retired['softDeleted'],
            'the fifth additional numbering sample preserves the highest retired number without changing the four-object example')
    stock(f, 8, 5, 5, 'the additional highest-number receipt and its soft deletion consume no stock')
    f.saved['numberingBaseline'] = {'mainFourIds': [value['id'] for value in received],
                                   'retiredMaximumId': retired['id'], 'maximumSequence': 5, 'nextSequence': 6}
    f.saved['targets'].extend([f.path(), f.path('qsos') + '?size=100', f.path('received-items') + '?size=100',
                               f.path('cards') + '?size=100', f.path('cards/deleted') + '?size=100',
                               f.path('eyeball-exchanges') + '?size=100', f.path('received-items') + '?deleted=true&size=100'])
    f.saved['cardSets'] = {'qsl': [value['cardId'] for value in qsl], 'online': [value['cardId'] for value in online_cards],
                           'offline': [value['cardId'] for value in local_cards]}
    f.saved['acceptance'] = {'totalQuantity': 200, 'initialAvailable': 180, 'initialOccupied': 20,
                             'initialAvailableAfterCreation': 160, 'releasedQsl': 2, 'finalOccupied': 18,
                             'finalAvailable': 162, 'receivedObjects': 4, 'additionalSoftDeletedNumberingSamples': 1}
    f.freeze()


def main():
    sys.stdout.reconfigure(encoding='utf-8')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=('smoke', 'readback'))
    parser.add_argument('--run', required=True)
    parser.add_argument('--base', choices=ORIGINS, default=BASE)
    parser.add_argument('--expected-version', default='3.0.0-m5.4.1')
    parser.add_argument('--fixture', type=Path, help='readback-only frozen fixture copy from the cold-backup archive')
    args = parser.parse_args()
    fixture = Fixture(args.mode, args.run, args.base, args.fixture)
    try:
        smoke(fixture, args.expected_version) if args.mode == 'smoke' else fixture.readback()
        passed = all(row['passed'] for row in fixture.checks)
    except Exception as error:
        fixture.finish(False, error)
        raise SystemExit(1)
    fixture.finish(passed)
    raise SystemExit(0 if passed else 1)


if __name__ == '__main__':
    main()
