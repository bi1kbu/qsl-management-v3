"""Dedicated M6-01 routes, mixed parcels, scoped views and restart readback.

Run only after root deploys the agreed ordinary/probe package:
  python tools/m6_01_smoke.py smoke --run verified --expected-version <version>
  python tools/m6_01_smoke.py readback --run verified
All writes belong to fresh BI1M601 instances, a fresh operator and one fresh
Bureau. Original M5 objects and user roles are never modified. Tokens and native
credentials stay in ignored .dev; public evidence has checks and counters only.
"""

import argparse
from contextlib import redirect_stdout
from copy import deepcopy
from datetime import datetime, timezone
import io
import json
import re
import secrets
import sys
import time
from urllib.parse import urlencode, urlsplit

import m0_smoke as native
from m0_smoke import API, BASE, CONSOLE, ROOT, STATE, STORE, request
from m5_03_smoke import write_json
from m5_05_smoke import Fixture as SharedFixture, IDS, RAW, PUBLIC, READ_ACTIONS, token


X, Y = 'JA1M601X', 'JA1M601Y'


class Fixture(SharedFixture):
    def __init__(self, mode, run):
        assert mode in ('smoke', 'readback') and re.fullmatch('[a-z0-9-]+', run)
        self.mode, self.run, self.read_base = mode, run, BASE
        self.file = ROOT / '.dev' / f'm6-01-{run}-fixture.json'
        self.credentials_file = ROOT / '.dev' / f'm6-01-{run}-credentials.json'
        self.checks, self.trace, self.step = [], [], 'load isolated M601 fixture'
        state, source = self.read(STATE), self.read(ROOT / '.dev/m2-03-fixture.json')
        assert state['base'] == source['base'] == BASE == 'http://127.0.0.1:8091'
        self.owner, self.admin = source['users']['owner'], state['admin']
        if mode == 'smoke':
            assert not self.file.exists() and not self.credentials_file.exists(), 'cannot resume or reuse a run'
            self.operator = {'name': 'm601-op-' + run + '-' + secrets.token_hex(4), 'password': 'M601!' + secrets.token_hex(16)}
            write_json(self.credentials_file, {'base': BASE, 'operator': self.operator})
            self.saved = {'base': BASE, 'complete': False, 'scopes': [], 'instances': [], 'resources': {},
                          'targets': [], 'rawTargets': [], 'attachments': {}, 'auditScopes': {}, 'publicReceipts': [],
                          'siteParcels': [], 'bureauIds': [], 'operatorName': self.operator['name'],
                          'auditDates': [datetime.now(timezone.utc).date().isoformat()]}
            self.save()
        else:
            self.saved = self.read(self.file)
            assert self.saved['base'] == BASE and self.saved['complete']
            self.operator = self.read(self.credentials_file)['operator']
        self.original_bytes = self.file.read_bytes()

    def path(self, resource=None, object_id=None, index=0, site=False):
        prefix = API if site else API + '/instances/' + self.saved['scopes'][index]
        return prefix + ('/' + resource if resource else '') + ('/' + object_id if object_id else '')

    def call(self, method, target, body=None, statuses=(200,), label='M601 HTTP', public=False, admin=False, user=None):
        assert target.startswith('/') and not target.startswith('//')
        route_path = urlsplit(target).path
        site = route_path == API + '/parcels' or route_path.startswith(API + '/parcels/')
        if public:
            assert method == 'POST' and target in (PUBLIC + '/view', PUBLIC + '/confirm')
            known = any(all(body.get(key) == row['body'][key] for key in ('parcelId', 'groupId', 'token'))
                        for row in self.saved['publicReceipts'])
            negative = statuses == (404,) and body.get('parcelId') in self.saved['resources'].get('parcels', [])
            assert known or negative, 'public body must remain inside a known dedicated parcel'
        if self.mode == 'readback':
            assert method == 'GET' or public and target == PUBLIC + '/view', 'readback refused a business mutation'
        elif method != 'GET':
            local = any(target.startswith(API + '/instances/' + scope + '/') for scope in self.saved['scopes'])
            creating = target == API + '/instances' and body and body.get('callsign') == 'BI1M601'
            governance = any(target == API + '/instance-governance/' + scope + '/block' for scope in self.saved['scopes'])
            account = target in (CONSOLE + '/users', CONSOLE + '/users/' + self.operator['name'] + '/permissions')
            if target == CONSOLE + '/users':
                assert body.get('name') == self.operator['name']
            bureau = target == API + '/bureaus' or any(target == API + '/bureaus/' + value for value in self.saved['bureauIds'])
            assert local or site or creating or governance or account or bureau or public, 'write outside new M601 fixture refused'
        selected = user or (self.admin if admin or site else self.owner)
        with redirect_stdout(io.StringIO()):
            status, value = request(method, target, body, user=None if public else selected)
        traced = {key: value for key, value in body.items() if key != 'password'} if target == CONSOLE + '/users' and body else body
        self.trace.append({'method': method, 'path': target, 'request': traced, 'response': value, 'status': status, 'label': label})
        self.checks.append({'check': label, 'status': status, 'passed': status in statuses})
        assert status in statuses, label + ': unexpected HTTP ' + str(status)
        print('PASS:', label, flush=True)
        return value

    def remember(self, resource, value, index=0, site=False):
        object_id = value[IDS[resource]]
        self.saved['resources'].setdefault(resource, []).append(object_id)
        self.saved['targets'].append(self.path(resource, object_id, index, site))
        self.saved['rawTargets'].append(STORE + '/' + RAW[resource] + '/' + object_id)
        self.saved['auditScopes'][object_id] = list(dict.fromkeys(group['callsignId'] for group in value['groups'])) if resource == 'parcels' else [self.saved['scopes'][index]]
        if site:
            self.saved['siteParcels'].append(object_id)
        self.save()
        return value

    def create(self, resource, index=0, **body):
        value = self.call('POST', self.path(resource, index=index), {'requestId': token(), **body}, (201,), 'create dedicated M601 ' + resource)
        return self.remember(resource, value, index)

    def get(self, resource, object_id, index=None, site=False, user=None):
        if index is None:
            scope = self.saved['auditScopes'].get(object_id, [self.saved['scopes'][0]])[0]
            index = self.saved['scopes'].index(scope)
        return self.call('GET', self.path(resource, object_id, index, site), user=user, label='read complete M601 ' + resource)

    def audits(self, object_id):
        result = []
        for scope in self.saved['auditScopes'][object_id]:
            page = 1
            while True:
                value = self.call('GET', API + '/instances/' + scope + '/audit?' + urlencode({
                    'from': min(self.saved['auditDates']), 'to': datetime.now(timezone.utc).date().isoformat(),
                    'objectId': object_id, 'page': page, 'size': 100}), label='read original scoped M601 audit')
                self.check(all(row['callsignId'] == scope and row['objectId'] == object_id for row in value['items']),
                           'audit result contains only the requested instance and object')
                result.extend(value['items'])
                if page * 100 >= value['total']:
                    break
                page += 1
        self.check(len(result) == len({row['id'] for row in result}), 'per-instance M601 audit identities remain unique')
        return result

    def readback(self, expected_version=None):
        self.step = 'read frozen M601 resources after the final ordinary-package restart'
        plugin = self.call('GET', '/apis/plugin.halo.run/v1alpha1/plugins/qsl-management', admin=True,
                           label='read restarted M601 package version')
        self.check(plugin['spec']['version'] == (expected_version or self.saved['pluginVersion'])
                   and plugin['status']['phase'] == 'STARTED',
                   'the explicitly expected ordinary version is started while the original fixture provenance is preserved')
        for target, before in self.saved['snapshot'].items():
            self.compare(self.call('GET', target, label='read complete frozen M601 response'), before,
                         'original M601 facts, versions, route, groups, members and permissions remain unchanged')
        allowed_reads = READ_ACTIONS | {'READ_NOTE'}
        for object_id, before in self.saved['audits'].items():
            current = {row['id']: row for row in self.audits(object_id)}
            original = {row['id']: row for row in before}
            self.compare({key: current.get(key) for key in original}, original,
                         'every original M601 audit event preserves its exact identity, actor, UTC time and content')
            self.check(all(row['action'] in allowed_reads and row['changes'] == []
                           for key, row in current.items() if key not in original),
                       'only recognized empty-change reads may follow the frozen M601 audit baseline')
        for row in self.saved['publicReceipts']:
            self.compare(self.call('POST', PUBLIC + '/view', row['body'], public=True,
                                   label='read original anonymous M601 receipt capability'), row['confirmed'],
                         'original group capability, exact Card set and confirmation time survive the restart')
        self.images()
        self.check(self.file.read_bytes() == self.original_bytes, 'original frozen M601 fixture bytes remain unchanged')

    def finish(self, passed, error=None):
        if error:
            self.checks.append({'check': 'failure during ' + self.step, 'passed': False, 'errorType': type(error).__name__})
            if self.mode == 'smoke':
                self.saved['failure'] = {'step': self.step, 'type': type(error).__name__, 'message': str(error)}
                self.save()
            print('FAIL:', self.step, type(error).__name__, flush=True)
        stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
        write_json(ROOT / '.dev' / f'm6-01-{self.run}-{self.mode}-{stamp}.json', {'passed': passed, 'trace': self.trace})
        target = ROOT / 'docs/delivery/evidence' / f'm6-01-http-{self.mode}-{self.run}.json'
        if target.exists():
            target = target.with_name(target.stem + '-' + stamp + '.json')
        write_json(target, {'passed': passed, 'mode': self.mode, 'checkCount': len(self.checks),
                            'passedCheckCount': sum(row['passed'] for row in self.checks), 'checks': self.checks})


def ref(card):
    return {'cardId': card['cardId'], 'cardVersion': card['version']}


def group(f, index, recipient, cards, email=None):
    return {'callsignId': f.saved['scopes'][index], 'recipientCallsign': recipient, 'email': email,
            'cards': [ref(card) for card in cards]}


def command(groups, route='DIRECT', bureau=None):
    return {'requestId': token(), 'route': route, 'bureauId': bureau['id'] if bureau else None,
            'bureauVersion': bureau['version'] if bureau else None, 'recipient': 'M601人工合并收件人',
            'addressLine1': '北京市海淀区', 'addressLine2': 'M601人工确认本次详细地址',
            'postalCode': None, 'country': None, 'phone': None, 'groups': groups}


def create_parcel(f, body, index=0, site=False, user=None, statuses=(201,)):
    value = f.call('POST', f.path('parcels', index=index, site=site), body, statuses,
                   'create explicitly selected M601 parcel', user=user)
    if statuses == (201,):
        f.remember('parcels', value, index, site)
    return value


def action(f, card, name, user=None):
    body = {'version': card['version']}
    if name == 'complete':
        body['method'] = 'HANDWRITTEN'
    if name.startswith('return'):
        body['requestId'] = token()
    index = f.saved['scopes'].index(f.saved['auditScopes'][card['cardId']][0])
    return f.call('POST', f.path('cards', card['cardId'], index) + '/' + name, body,
                  label='continue existing M601 Card ' + name, user=user)


def add(f, parcel, groups, body=None, site=False, user=None, statuses=(200,)):
    return f.call('POST', f.path('parcels', parcel['parcelId'], site=site) + '/add-cards',
                  body or {'requestId': token(), 'version': parcel['version'], 'groups': groups}, statuses,
                  'append explicit Card selection with a stable request identity', user=user)


def return_card(f, parcel, card, body=None, site=False, user=None, statuses=(200,)):
    return f.call('POST', f.path('parcels', parcel['parcelId'], site=site) + '/remove-card',
                  body or {'requestId': token(), 'version': parcel['version'], **ref(card)}, statuses,
                  'move one made Card out without changing other members or its frozen production', user=user)


def receipt(f, parcel, item, index=0, site=False, user=None):
    target = f.path('parcels', parcel['parcelId'], index, site) + '/receipt-link?' + urlencode({'groupId': item['groupId']})
    value = f.call('GET', target, label='read one group capability privately', user=user)
    pid, gid, secret = value['path'].split('#', 1)[1].split('/')
    row = {'body': {'parcelId': pid, 'groupId': gid, 'token': secret}, 'groupScope': item['callsignId']}
    f.saved['publicReceipts'].append(row)
    f.save()
    return row


def confirm(f, row, expected_ids):
    before = f.call('POST', PUBLIC + '/view', row['body'], public=True, label='anonymous reads one current group')
    f.check(set(before) == {'senderCallsign', 'recipientCallsign', 'cards', 'confirmedAt', 'hasSubsequentShipment'}
            and {value['cardId'] for value in before['cards']} == set(expected_ids),
            'public receipt contains exactly its own selected Card set and no group structure or contact data')
    f.check(all(set(value) == {'cardId', 'qsos', 'type', 'exchangeDate', 'exchangeTime'}
                and all(set(qso) == {'qsoDate', 'mode', 'band'} for qso in value['qsos']) for value in before['cards']),
            'public Card summaries expose no full QSO, received source, private location, message or per-group email')
    value = f.call('POST', PUBLIC + '/confirm', {**row['body'], 'acknowledgement': 'ALL_RECEIVED'},
                   public=True, label='explicitly confirm only this current group')
    f.check(value['confirmedAt'] is not None and f.call('POST', PUBLIC + '/confirm',
            {**row['body'], 'acknowledgement': 'ALL_RECEIVED'}, public=True,
            label='repeat the exact group acknowledgement') == value, 'group confirmation preserves its original result and UTC time')
    row['confirmed'] = value
    f.save()


def grant(f, level, current=None):
    if current is None:
        return f.call('POST', f.path('grants'), {'requestId': token(), 'username': f.operator['name'],
                      'p01': 'READ', 'p02': 'READ', 'p03': level}, (201,), 'grant only new instance A to the new operator')
    return f.call('PUT', f.path('grants', current['grantId']), {**{key: current[key] for key in
                  ('version', 'active', 'p01', 'p02')}, 'p03': level}, label='adjust the dedicated operator grant')


def change_role(f, roles):
    f.call('POST', CONSOLE + '/users/' + f.operator['name'] + '/permissions', {'roles': roles}, admin=True,
           label='change only the newly provisioned operator native role')
    native.SESSIONS.pop((f.read_base, f.operator['name']), None)
    cookie_prefix = 'm0-restore-' if f.read_base.endswith(':8092') else ''
    (ROOT / '.dev' / (cookie_prefix + f.operator['name'] + '.cookies')).unlink(missing_ok=True)
    time.sleep(2)


def pool(f):
    f.step = 'fresh instances, fresh operator and independent compatible inventory'
    f.call('POST', CONSOLE + '/users', {**f.operator, 'displayName': f.operator['name'],
           'email': f.operator['name'] + '@example.invalid', 'roles': ['qsl-management-operator']},
           (200, 201), 'provision one dedicated operator without changing old users', admin=True)
    for index in range(2):
        instance = f.call('POST', API + '/instances', {'requestId': token(), 'callsign': 'BI1M601'},
                          (201,), 'create a new same-name distinct M601 instance')
        f.saved['scopes'].append(instance['callsignId'])
        f.saved['instances'].append(instance)
        f.save()
    f.saved['designs'], f.saved['batches'] = [], []
    for index in range(2):
        design = f.create('carddesigns', index, name='M601 shared design', purpose='BOTH', qsoCapacity=1,
                          enabled=True, designVersion='1')
        batch = f.create('cardbatches', index, cardDesignId=design['cardDesignId'], name='M601 stock',
                         totalQuantity=30, initialAvailable=30, enabled=True)
        f.saved['designs'].append(design)
        f.saved['batches'].append(batch)
    f.saved['qsoOriginals'] = {}
    cards = [[], []]
    for index, calls in enumerate(([X, X, Y, X, Y, X], [X, X])):
        for minute, call in enumerate(calls):
            qso = f.create('qsos', index, activityId=f.saved['instances'][index]['defaultActivity']['activityId'],
                           qsoDate='2026-10-28', timeOn=f'10:{minute:02d}', stationCallsign='BI1M601/P', call=call + '/P',
                           mode='SSB', band='20m', myCity='M601我方原文', address='候选地址' + str(minute), qth='M601对方原文')
            f.saved['qsoOriginals'][qso['qsoId']] = qso
            made = f.create('cards', index, batchId=f.saved['batches'][index]['batchId'], qsoIds=[qso['qsoId']])
            cards[index].append(made if index == 0 and minute == 5 else action(f, made, 'complete'))
    eyes = []
    f.saved['exchangeOriginals'] = {}
    for index in range(2):
        fields = {'stationCallsign': 'BI1M601/P', 'call': X + '/P', 'exchangeDate': '2026-10-28',
                  'exchangeTime': '11:12', 'location': 'M601私有地点', 'message': 'M601私有留言'}
        exchange = f.create('eyeball-exchanges', index, source='M601 private source', fields=fields)
        f.saved['exchangeOriginals'][exchange['id']] = exchange
        eye = f.call('POST', f.path('eyeball-cards', index=index), {'requestId': token(),
            'batchId': f.saved['batches'][index]['batchId'], 'exchangeId': exchange['id'],
            'exchangeVersion': exchange['version'], 'designVersion': f.saved['designs'][index]['version'],
            'batchVersion': f.saved['batches'][index]['version']}, (201,), 'create one normal online eye Card')
        eye = f.remember('cards', eye, index)
        f.call('PUT', f.path('cards', eye['cardId'], index) + '/eyeball', {'version': eye['version'],
               'fields': {**fields, 'call': Y + '/P'}, 'occasion': None}, (409,),
               'created eye Card cannot silently change its confirmed complete recipient callsign')
        f.compare(f.get('cards', eye['cardId']), eye, 'rejected eye recipient change leaves the complete original Card unchanged')
        eyes.append(action(f, eye, 'complete'))
    item = f.create('received-items', fields={'kind': 'EYEBALL', 'call': X + '/P', 'receivedDate': '2026-10-28',
                    'name': None, 'note': 'M601直接来物来源不公开'}, images=[])
    direct_eye = f.call('POST', f.path('received-items', item['id']) + '/reply-eyeball', {'requestId': token(),
        'batchId': f.saved['batches'][0]['batchId'], 'designVersion': f.saved['designs'][0]['version'],
        'batchVersion': f.saved['batches'][0]['version'], 'receivedVersion': item['version'], 'kind': 'ONLINE',
        'fields': {'stationCallsign': 'BI1M601/P', 'call': X + '/P', 'exchangeDate': '2026-10-28',
                   'exchangeTime': '12:34', 'location': None, 'message': None}, 'occasion': None, 'reason': None},
        (201,), 'create direct received-source online eye Card for the mixed parcel')
    direct_eye = action(f, f.remember('cards', direct_eye), 'complete')
    offline_source = f.create('eyeball-exchanges', source=None, kind='OFFLINE', fields={
        'stationCallsign': 'BI1M601/P', 'call': X + '/P', 'exchangeDate': '2026-10-28', 'exchangeTime': '13:14',
        'location': None, 'message': None}, offline={'occasion': 'M601线下不可入邮包样本',
        'ownGiving': 'UNKNOWN', 'partnerGiving': 'UNKNOWN', 'note': None})
    f.saved['exchangeOriginals'][offline_source['id']] = offline_source
    offline_card = f.call('POST', f.path('eyeball-cards'), {'requestId': token(), 'batchId': f.saved['batches'][0]['batchId'],
        'exchangeId': offline_source['id'], 'exchangeVersion': offline_source['version'],
        'designVersion': f.saved['designs'][0]['version'], 'batchVersion': f.saved['batches'][0]['version']},
        (201,), 'create one completed offline Card that must remain outside postal packing')
    offline_card = action(f, f.remember('cards', offline_card), 'complete')
    f.saved['offlineCard'] = offline_card
    f.saved['stockOriginals'] = [f.get('cardbatches', batch['batchId'], index) for index, batch in enumerate(f.saved['batches'])]
    f.save()
    return cards[0], cards[1], eyes[0], eyes[1], direct_eye


def edit_command(parcel, **changes):
    return {'version': parcel['version'], 'route': parcel['route'], 'bureauId': parcel['bureauId'],
            'bureauVersion': parcel['bureauVersion'], **{key: parcel[key] for key in
            ('recipient', 'addressLine1', 'addressLine2', 'postalCode', 'country', 'phone')},
            'groupEmails': [{'groupId': row['groupId'], 'email': row['email']} for row in parcel['groups'] if row['active']],
            **changes}


def dispatch(f, parcel, site=False, user=None):
    return f.call('POST', f.path('parcels', parcel['parcelId'], site=site) + '/dispatch',
                  {'version': parcel['version'], 'method': 'POST', 'trackingNumber': None},
                  label='record explicit physical dispatch without optional email or tracking', user=user)


def listing(f, query, expected, index=0, site=False, user=None):
    if site and 'senderId' not in query:
        query = {'senderId': f.saved['scopes'][0], **query}
    value = f.call('GET', f.path('parcels', index=index, site=site) + '?' + urlencode({**query, 'size': 100}),
                   label='query scoped route and send-receive state before pagination', user=user)
    f.check(value['total'] == len(expected) and {row['parcelId'] for row in value['items']} == set(expected),
            'combined parcel filters return exactly the expected visible parcels')
    return value


def direct_flow(f, a, ea):
    f.step = 'same-instance mixed packing, manual contact and append idempotency'
    create_parcel(f, command([group(f, 0, X, [f.saved['offlineCard']])]), statuses=(409,))
    create_parcel(f, command([group(f, 0, X, [a[5]])]), statuses=(409,))
    stale = command([group(f, 0, X, [a[1]])])
    stale['groups'][0]['cards'][0]['cardVersion'] += 1
    create_parcel(f, stale, statuses=(409,))
    original = command([group(f, 0, X, [a[0], ea], 'first-choice@example.invalid')])
    parcel = create_parcel(f, original)
    f.check(f.call('POST', f.path('parcels'), original, (201,), 'replay original same-instance packing command') == parcel,
            'creation replay preserves the one physical parcel and original membership')
    duplicate = command([group(f, 0, X, [a[0], a[0]])])
    create_parcel(f, duplicate, statuses=(400,))
    create_parcel(f, command([group(f, 0, X, [a[0]])]), statuses=(409,))
    f.check({row['type'] for row in (a[0], ea)} == {'QSL', 'EYEBALL_ONLINE'}
            and len(parcel['groups']) == 1 and set(parcel['groups'][0]['cardIds']) == {a[0]['cardId'], ea['cardId']},
            'ordinary instance packing permits QSL and online eye cards in one group')
    add(f, parcel, [group(f, 0, X, [a[1]], 'chosen-manually@example.invalid')], statuses=(409,))
    parcel = f.call('PUT', f.path('parcels', parcel['parcelId']), edit_command(parcel,
        recipient='M601人工选用收件人', addressLine1='北京市东城区', addressLine2='M601人工合并的本次地址',
        groupEmails=[{'groupId': parcel['groups'][0]['groupId'], 'email': 'chosen-manually@example.invalid'}]),
        label='explicitly choose a merged physical address and one conflicting group email')
    f.check(parcel['addressLine1'] == '北京市东城区' and parcel['addressLine2'] == 'M601人工合并的本次地址'
            and parcel['groups'][0]['email'] == 'chosen-manually@example.invalid' and parcel['email'] is None,
            'manual physical contact and selected group email are stored separately without an automatic winner')
    f.check(f.call('POST', f.path('parcels'), original, (201,), 'replay original packing after manual contact correction') == parcel,
            'an original creation replay preserves the corrected current contact and group email')
    append = {'requestId': token(), 'version': parcel['version'],
              'groups': [group(f, 0, X, [a[1]], 'chosen-manually@example.invalid')]}
    parcel = add(f, parcel, [], body=append)
    f.check(add(f, parcel, [], body=append) == parcel, 'same append command adds no second membership or new version')
    add(f, parcel, [], body={**append, 'groups': [group(f, 0, X, [a[5]], 'chosen-manually@example.invalid')]}, statuses=(409,))
    parcel = add(f, parcel, [group(f, 0, Y, [a[2]])])
    historical_group = next(row['groupId'] for row in parcel['groups'] if row['recipientCallsign'] == Y)

    f.step = 'two consecutive removals and historical empty group isolation'
    first_command = {'requestId': token(), 'version': parcel['version'], **ref(a[0])}
    parcel = return_card(f, parcel, a[0], body=first_command)
    parcel = return_card(f, parcel, a[1])
    f.check(return_card(f, parcel, a[0], body=first_command) == parcel,
            'replaying the first return after a second return cannot restart or overwrite the later task')
    f.check(set(next(row['cardIds'] for row in parcel['groups'] if row['recipientCallsign'] == X)) == {ea['cardId']},
            'two separate returned QSL cards leave the online sibling in its original group')
    returned = f.get('cards', a[0]['cardId'])
    snapshot = returned['qsoSnapshots'][0]
    fields = {key: value for key, value in snapshot.items() if key not in ('qsoId', 'activityId', 'activityName')}
    f.call('PUT', f.path('cards', returned['cardId']) + '/qsos/' + snapshot['qsoId'],
           {**fields, 'version': returned['version'], 'call': 'JA1CHANGED/P', 'callSubject': 'JA1CHANGED',
            'confirmIncomplete': True}, (409,), 'returned QSL Card cannot change its confirmed complete recipient callsign')
    f.compare(f.get('cards', returned['cardId']), returned, 'rejected returned-QSL recipient change preserves the original Card and version')
    parcel = return_card(f, parcel, a[2])
    f.check(any(row['groupId'] == historical_group and not row['active'] and row['cardIds'] == [] for row in parcel['groups']),
            'returning the last Card keeps a historical empty group with no current members')
    a[2] = f.get('cards', a[2]['cardId'])
    add(f, parcel, [group(f, 0, X, [a[2]], 'chosen-manually@example.invalid')], statuses=(409,))
    parcel = add(f, parcel, [group(f, 0, Y, [a[2]])])
    current = next(row for row in parcel['groups'] if row['recipientCallsign'] == Y and row['active'])
    f.check(current['groupId'] != historical_group and len([row for row in parcel['groups'] if row['recipientCallsign'] == Y]) == 2,
            'a later same-recipient append creates a new current group and never revives the historical empty identity')
    parcel = dispatch(f, parcel)
    f.check(add(f, parcel, [], body=append) == parcel,
            'old append replay after return and dispatch never revives a removed Card or changes the current group set')
    f.call('GET', f.path('parcels', parcel['parcelId']) + '/receipt-link?' + urlencode({'groupId': historical_group}),
           statuses=(404,), label='historical empty group cannot regain a receipt capability')
    rows = [receipt(f, parcel, item) for item in parcel['groups'] if item['active']]
    confirm(f, rows[0], next(item['cardIds'] for item in parcel['groups'] if item['groupId'] == rows[0]['body']['groupId']))
    listing(f, {'route': 'DIRECT', 'received': 'PARTIAL', 'dispatched': 'true'}, [parcel['parcelId']])
    confirm(f, rows[1], next(item['cardIds'] for item in parcel['groups'] if item['groupId'] == rows[1]['body']['groupId']))
    listing(f, {'route': 'DIRECT', 'received': 'ALL', 'dispatched': 'true'}, [parcel['parcelId']])
    for card in (ea, a[2]):
        f.compare(f.get('cards', card['cardId']), card, 'packing, dispatch and final confirmation preserve the independent made Card')
    return f.get('parcels', parcel['parcelId'])


def bureau_fields(**changes):
    return {'name': 'M601正式局', 'country': 'CN', 'recipient': 'M601正式局收件人',
            'addressLine1': '北京市海淀区', 'addressLine2': 'M601正式名录地址',
            'postalCode': None, 'serviceArea': None, 'phone': None, 'email': 'bureau@example.invalid',
            'instructions': None, 'verifiedAt': None, 'enabled': True, **changes}


def private_view(f, value, mixed, b, eb):
    scope = f.saved['scopes'][0]
    hidden = {f.saved['scopes'][1], b[0]['cardId'], eb['cardId'], 'b-hidden@example.invalid'}
    hidden.update(row['groupId'] for row in mixed['groups'] if row['callsignId'] != scope)
    encoded = json.dumps(value, ensure_ascii=False)
    f.check(all(secret not in encoded for secret in hidden),
            'instance-local response exposes no foreign instance, group, Card, private email or hidden membership')
    parcel = value.get('parcel', value)
    f.check(parcel['partial'] and not parcel['canManage'] and not parcel['canRetryAudit']
            and all(row['callsignId'] == scope for row in parcel['groups']),
            'mixed physical contact may be read while foreign groups and whole-parcel management stay outside the instance view')


def mixed_flow(f, a, b, eb, direct_eye, direct):
    f.step = 'official Bureau route snapshots and superuser-only cross-instance packing'
    bureau = f.call('POST', API + '/bureaus', {'requestId': token(), **bureau_fields()}, (201,),
                    'create one dedicated official Bureau')
    f.saved['bureauIds'].append(bureau['id'])
    f.saved['targets'].append(API + '/bureaus/' + bureau['id'])
    f.save()
    selected = [group(f, 0, X, [a[3], direct_eye], 'a-private@example.invalid'), group(f, 0, Y, [a[4]]),
                group(f, 1, X, [b[0], eb], 'b-hidden@example.invalid')]
    old_command = command(selected, 'BUREAU', bureau)
    create_parcel(f, old_command, user=f.owner, statuses=(403,))
    create_parcel(f, old_command, site=True, user=f.owner, statuses=(403,))
    updated = f.call('PUT', API + '/bureaus/' + bureau['id'], {'version': bureau['version'],
                     **bureau_fields(name='M601更新后的正式局', addressLine2='M601更新后的正式名录地址')},
                     label='change only the dedicated Bureau before final manual selection')
    create_parcel(f, old_command, site=True, statuses=(409,))
    body = command(selected, 'BUREAU', updated)
    body.update(recipient='M601本次人工中转收件人', addressLine1='北京市朝阳区', addressLine2='M601本次人工核对中转地址')
    mixed = create_parcel(f, body, site=True)
    f.check(len(mixed['groups']) == 3 and len({(row['callsignId'], row['recipientCallsign']) for row in mixed['groups']}) == 3,
            'same-name instances A to X, A to Y and B to X retain three distinct current group identities')
    f.check(mixed['route'] == 'BUREAU' and mixed['bureauId'] == updated['id'] and mixed['bureauVersion'] == updated['version']
            and mixed['addressLine1'] == body['addressLine1'] and mixed['addressLine2'] == body['addressLine2'],
            'Bureau selection and explicitly chosen physical contact form an independent snapshot')
    f.call('PUT', API + '/bureaus/' + bureau['id'], {'version': updated['version'], **bureau_fields(
           name='M601后来停用的局', addressLine2='M601后来修改的名录地址', enabled=False)}, label='disable the selected directory entry after packing')
    f.compare(f.get('parcels', mixed['parcelId'], site=True), mixed, 'later directory edits and disablement never rewrite a packed route snapshot')
    create_parcel(f, command([group(f, 1, X, [b[1]])], 'BUREAU', updated), site=True, statuses=(409,))
    original_return = {'requestId': token(), 'version': mixed['version'], **ref(b[0])}
    mixed = return_card(f, mixed, b[0], body=original_return, site=True)

    b[0] = f.get('cards', b[0]['cardId'])
    mixed = add(f, mixed, [group(f, 1, X, [b[0]], 'b-hidden@example.invalid')], site=True)
    f.check(return_card(f, mixed, b[0], body=original_return, site=True) == mixed,
            'an old completed cross-instance return cannot remove a later explicitly re-appended frozen Card')

    f.step = 'scoped mixed-parcel reads, private email isolation and whole-parcel permissions'
    shared = grant(f, 'READ')
    direct_group = next(row for row in direct['groups'] if row['active'])
    f.call('GET', f.path('parcels', direct['parcelId']) + '/receipt-link?' + urlencode({'groupId': direct_group['groupId']}),
           statuses=(403,), label='P03 read cannot obtain even its own already-dispatched group token', user=f.operator)
    target = f.path('parcels', mixed['parcelId'])
    for suffix in ('', '/status'):
        value = f.call('GET', target + suffix, user=f.operator, label='read only instance A inside the mixed physical parcel')
        private_view(f, value, mixed, b, eb)
    scoped = f.get('parcels', mixed['parcelId'], user=f.operator)
    f.check(scoped['addressLine1'] == body['addressLine1'] and scoped['addressLine2'] == body['addressLine2'],
            'authorized instance A may inspect the shared physical postal contact')
    value = f.call('GET', f.path('cards', a[3]['cardId']) + '/delivery', user=f.operator,
                   label='read scoped Card delivery without exposing the other sender')
    private_view(f, value, mixed, b, eb)
    f.call('GET', f.path('parcels', mixed['parcelId'], site=True), user=f.operator, statuses=(403,),
           label='instance sharing does not grant site-level parcel access')
    first_a = next(row for row in mixed['groups'] if row['callsignId'] == f.saved['scopes'][0])
    f.call('GET', target + '/receipt-link?' + urlencode({'groupId': first_a['groupId']}), user=f.operator,
           statuses=(409,), label='undispatched parcel offers no receipt link even for its own group')
    for method, path, payload in (
        ('PUT', target, edit_command(mixed)), ('POST', target + '/dispatch', {'version': mixed['version'], 'method': 'POST'}),
        ('POST', target + '/remove-card', {'requestId': token(), 'version': mixed['version'], **ref(a[3])}),
        ('POST', target + '/retry-audit', None)):
        f.call(method, path, payload, (403,), 'ordinary owner of both instances cannot perform a whole mixed-parcel operation')
    shared = grant(f, 'OPERATE', shared)
    add(f, mixed, [group(f, 0, X, [a[5]], 'a-private@example.invalid')], user=f.operator, statuses=(403,))
    rows = listing(f, {'route': 'BUREAU', 'dispatched': 'false', 'received': 'NONE'}, [mixed['parcelId']], user=f.operator)
    private_view(f, rows['items'][0], mixed, b, eb)
    listing(f, {'senderId': f.saved['scopes'][1], 'route': 'BUREAU'}, [mixed['parcelId']], site=True)
    for query in ({'received': 'BAD'}, {'route': 'BAD'}, {'page': 0}, {'size': 101}, {'dispatched': 'bad'},
                  {'from': '2026-10-29', 'to': '2026-10-28'}):
        f.call('GET', f.path('parcels') + '?' + urlencode(query), statuses=(400,), label='invalid route, state, date or pagination input is rejected')
    f.saved['grant'] = shared
    f.save()
    return mixed


def blocked_flow(f, a, mixed):
    f.step = 'blocking does not interrupt existing Card continuation or public confirmation'
    gov = API + '/instance-governance/' + f.saved['scopes'][0]
    state = f.call('GET', gov, admin=True, label='read dedicated A governance')
    f.call('PUT', gov + '/block', {'version': state['version'], 'blocked': True}, admin=True, label='block only the new A instance')
    f.get('cards', a[5]['cardId'], user=f.operator)
    a[5] = action(f, a[5], 'complete', f.operator)
    old = create_parcel(f, command([group(f, 0, X, [a[5]])]), user=f.operator)
    old = dispatch(f, old, user=f.operator)
    own_group = old['groups'][0]
    row = receipt(f, old, own_group, user=f.operator)
    confirm(f, row, own_group['cardIds'])
    for resource, payload in (
        ('cards', {'requestId': token(), 'batchId': f.saved['batches'][0]['batchId'], 'qsoIds': [next(iter(f.saved['qsoOriginals']))]}),
        ('qsos', {'requestId': token(), 'qsoDate': '2026-10-28', 'timeOn': '13:00', 'stationCallsign': 'BI1M601/P',
                  'call': X, 'mode': 'SSB', 'band': '20m', 'myCity': 'M601', 'qth': 'M601'}),
        ('eyeball-exchanges', {'requestId': token(), 'fields': {'stationCallsign': 'BI1M601', 'call': X,
                  'exchangeDate': '2026-10-28', 'exchangeTime': '13:00'}}),
        ('received-items', {'requestId': token(), 'fields': {'kind': 'OTHER', 'call': None,
                  'receivedDate': '2026-10-28', 'name': 'blocked new object', 'note': None}, 'images': []})):
        f.call('POST', f.path(resource), payload, (403,), 'blocked instance still rejects new ' + resource)
    mixed = dispatch(f, mixed, site=True)
    capabilities = [receipt(f, mixed, item, site=True) for item in mixed['groups'] if item['active']]
    own = next(item for item in mixed['groups'] if item['callsignId'] == f.saved['scopes'][0])
    foreign = next(item for item in mixed['groups'] if item['callsignId'] == f.saved['scopes'][1])
    allowed = f.call('GET', f.path('parcels', mixed['parcelId']) + '/receipt-link?' + urlencode({'groupId': own['groupId']}),
                     user=f.operator, label='P03 operate may obtain only its own dispatched mixed-parcel group link while blocked')
    f.check(allowed['path'].split('#', 1)[1].split('/')[1] == own['groupId'],
            'the instance-local capability remains bound to its own confirmation group')
    f.call('GET', f.path('parcels', mixed['parcelId']) + '/receipt-link?' + urlencode({'groupId': foreign['groupId']}),
           user=f.operator, statuses=(404,), label='instance-local receipt lookup cannot select a foreign dispatched group')
    for item in capabilities:
        f.call('POST', PUBLIC + '/view', item['body'], public=True, label='existing A and B public group entries remain available while A is blocked')
    f.call('POST', PUBLIC + '/view', {**capabilities[0]['body'], 'token': capabilities[-1]['body']['token']}, (404,),
           public=True, label='swapping another current group token never broadens the public scope')
    scope_a = [row for row in capabilities if row['groupScope'] == f.saved['scopes'][0]]
    scope_b = next(row for row in capabilities if row['groupScope'] == f.saved['scopes'][1])
    for item in scope_a:
        ids = next(group['cardIds'] for group in mixed['groups'] if group['groupId'] == item['body']['groupId'])
        confirm(f, item, ids)
    listing(f, {'route': 'BUREAU', 'received': 'ALL'}, [mixed['parcelId']], user=f.operator)
    listing(f, {'route': 'BUREAU', 'received': 'NONE'}, [mixed['parcelId']], index=1)
    listing(f, {'route': 'BUREAU', 'received': 'ALL'}, [mixed['parcelId']], site=True)
    global_partial = f.call('GET', f.path('parcels', site=True) + '?' + urlencode({
        'route': 'BUREAU', 'received': 'PARTIAL', 'size': 100}),
        label='administrator queries overall partial receipt independently of a sender projection')
    f.check(mixed['parcelId'] in {item['parcelId'] for item in global_partial['items']},
            'the physical parcel remains globally partial while A is fully received and B is not')
    ids = next(group['cardIds'] for group in mixed['groups'] if group['groupId'] == scope_b['body']['groupId'])
    confirm(f, scope_b, ids)

    f.step = 'the current QSL group controls existing Card access independently of blocking'
    change_role(f, [])
    f.call('GET', f.path('cards', a[5]['cardId']), statuses=(403,), label='revoked operator cannot continue an old Card even while blocking is ignored', user=f.operator)
    f.call('POST', PUBLIC + '/view', row['body'], public=True, label='anonymous confirmed capability does not inherit a staff role revocation')
    change_role(f, ['qsl-management-operator'])
    f.call('GET', f.path('cards', a[5]['cardId']), label='restoring the operator group restores existing Card access while blocked', user=f.operator)
    state = f.call('GET', gov, admin=True, label='reread blocked A governance')
    f.call('PUT', gov + '/block', {'version': state['version'], 'blocked': False}, admin=True,
           label='unblock the dedicated A instance')
    f.call('GET', f.path('cards', a[5]['cardId']), label='the same operator retains access after unblocking', user=f.operator)
    current = next(value for value in f.call('GET', f.path('grants') + '?size=100', label='read only the dedicated A grant')['items']
                   if value['username'] == f.operator['name'])
    f.check(current['effective'] and current['version'] == f.saved['grant']['version'],
            'blocking and group restoration do not rewrite the active grant')
    f.save()
    return old


def smoke(f, version):
    plugin = f.call('GET', '/apis/plugin.halo.run/v1alpha1/plugins/qsl-management', admin=True,
                    label='read deployed M601 package version')
    f.check(plugin['spec']['version'] == version and plugin['status']['phase'] == 'STARTED', 'the expected M601 package is ready')
    f.saved['pluginVersion'] = version
    a, b, ea, eb, direct_eye = pool(f)
    direct = direct_flow(f, a, ea)
    mixed = mixed_flow(f, a, b, eb, direct_eye, direct)
    blocked_flow(f, a, mixed)
    f.step = 'all shared source facts and original batch occupation remain independent'
    for object_id, before in f.saved['qsoOriginals'].items():
        f.compare(f.get('qsos', object_id), before, 'all original QSO facts, Chinese text and versions remain unchanged')
    for object_id, before in f.saved['exchangeOriginals'].items():
        f.compare(f.get('eyeball-exchanges', object_id), before, 'parcel operations never rewrite original eye exchange facts')
    for index, before in enumerate(f.saved['stockOriginals']):
        f.compare(f.get('cardbatches', before['batchId'], index), before, 'packing, appending, returns, dispatch and receipt never allocate or release stock')
    f.saved['targets'].extend([f.path('parcels') + '?size=100', f.path('parcels', index=1) + '?size=100',
                               f.path('parcels', site=True) + '?' + urlencode({'senderId': f.saved['scopes'][0], 'size': 100})])
    for item in (direct, mixed):
        for index in range(2):
            if any(row['callsignId'] == f.saved['scopes'][index] for row in item['groups']):
                target = f.path('parcels', item['parcelId'], index)
                if target not in f.saved['targets']:
                    f.saved['targets'].append(target)
    f.freeze()


def main():
    sys.stdout.reconfigure(encoding='utf-8')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=('smoke', 'readback'))
    parser.add_argument('--run', required=True)
    parser.add_argument('--expected-version')
    args = parser.parse_args()
    fixture = Fixture(args.mode, args.run)
    try:
        if args.mode == 'smoke':
            assert args.expected_version, 'smoke requires an explicit expected package version'
            smoke(fixture, args.expected_version)
        else:
            fixture.readback(args.expected_version)
        passed = all(row['passed'] for row in fixture.checks)
    except Exception as error:
        fixture.finish(False, error)
        raise SystemExit(1)
    fixture.finish(passed)
    raise SystemExit(0 if passed else 1)


if __name__ == '__main__':
    main()
