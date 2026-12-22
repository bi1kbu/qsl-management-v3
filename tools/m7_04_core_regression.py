"""Core postal-card regression on the restored M7-04 target only.

Run only after the ordinary package has resumed the three recovery fixtures.
All requests, responses and receipt capabilities stay in the private journal.
An unknown write outcome stops a rerun for inspection; it is never resent here.
"""

import argparse
from datetime import datetime, timezone
import hashlib
import json
from urllib.parse import urlencode
import uuid

import m7_04_env as env

PUBLIC = '/apis/api.qsl.halo.run/v1alpha1/receipt'
SOURCE_FIXTURE = env.directory('source') / 'tasks/build.json'
JOURNAL = env.directory('target') / 'core-regression.json'
QSO_FIELDS = ('qsoDate', 'timeOn', 'stationCallsign', 'call', 'mode', 'band', 'freq',
              'myCity', 'myGridsquare', 'qth', 'address', 'gridsquare', 'callSubject',
              'myRig', 'myAntenna', 'myFeedline', 'txPwr', 'rig', 'antenna', 'feedline',
              'rxPwr', 'details')
CORRECTED_QTH = 'M7-04恢复后人工更正原通联，原卡快照保持'
VOID_REASON = 'M7-04收件确认后发现卡片污损，作废并重新制作'


def now():
    return datetime.now(timezone.utc).isoformat()


class Regression:
    def __init__(self):
        name, profile, _ = env.active()
        assert name == 'target', 'core mutations are restricted to the independent-restore target'
        assert profile['artifactKind'] == 'ordinary', 'core regression requires the ordinary package'
        self.fixture = env.read(SOURCE_FIXTURE)
        assert self.fixture['passed'] and self.fixture['evidence']['expectedCreatedAfterResume'] == 2
        self.scope = env.API + '/instances/' + self.fixture['callsignId']
        self.profile = profile
        source_hash = hashlib.sha256(SOURCE_FIXTURE.read_bytes()).hexdigest()
        if JOURNAL.exists():
            self.saved = env.read(JOURNAL)
            assert self.saved['runId'] == profile['runId'] and self.saved['fixtureSha256'] == source_hash
            assert self.saved['base'] == env.BASE and self.saved['version'] == profile['version']
        else:
            restored = env.read(env.directory('target') / 'plugin-restore.json')
            assert restored['job']['state'] == 'COMPLETED' and restored['job']['detachAccounts'] is False
            self.saved = {'base': env.BASE, 'runId': profile['runId'], 'version': profile['version'],
                          'fixtureSha256': source_hash, 'createdAt': now(), 'completed': False,
                          'steps': {}, 'checks': {}, 'observations': []}
            self.save()
        users = env.read(env.directory('target') / 'credentials.json')
        self.clients = {'admin': env.Client(users['admin'], 'target'),
                        'operator': env.Client(users['operator'], 'target'),
                        'public': env.Client(profile='target')}
        self.current_step = 'startup'

    def save(self):
        temporary = JOURNAL.with_suffix('.json.tmp')
        env.write(temporary, self.saved)
        temporary.replace(JOURNAL)

    def guard(self, method, path, body, actor):
        assert path.startswith(self.scope + '/') or path in (PUBLIC + '/view', PUBLIC + '/confirm')
        if actor == 'public':
            assert method == 'POST' and path in (PUBLIC + '/view', PUBLIC + '/confirm')
            capability = self.saved.get('capability')
            assert capability and all(body.get(key) == capability[key] for key in ('parcelId', 'groupId', 'token'))
        else:
            assert actor in ('admin', 'operator') and path.startswith(self.scope + '/')
        if method != 'GET' and path != PUBLIC + '/view':
            name, profile, _ = env.active()
            assert name == 'target' and profile['runId'] == self.saved['runId']
            assert profile['artifactKind'] == 'ordinary'

    def step(self, label, method, path, body=None, actor='admin', expected=(200,), request_id=False):
        self.current_step = label
        steps = self.saved['steps']
        if label not in steps:
            command = dict(body) if body is not None else None
            step_id = str(uuid.uuid4())
            if request_id:
                assert command is not None and 'requestId' not in command
                command['requestId'] = step_id
            steps[label] = {'stepId': step_id, 'method': method, 'path': path, 'body': command,
                            'actor': actor, 'expected': list(expected), 'startedAt': now()}
            self.save()
        step = steps[label]
        comparison = dict(step['body']) if step['body'] is not None else None
        if request_id:
            assert comparison.pop('requestId') == step['stepId']
        assert (step['method'], step['path'], comparison, step['actor'], step['expected']) == (
            method, path, body, actor, list(expected)), 'saved command differs; do not replace its identity'
        if 'response' not in step:
            if step.get('sent') and method != 'GET' and path != PUBLIC + '/view':
                raise RuntimeError('prior write outcome is unknown; inspect the private journal before proceeding')
            self.guard(method, path, step['body'], actor)
            step['sent'] = True
            self.save()
            status, value = self.clients[actor].raw(method, path, step['body'])
            step.update(status=status, response=value, finishedAt=now())
            self.save()
        assert step['status'] in expected, label + ': unexpected HTTP ' + str(step['status'])
        return step['response']

    def read_now(self, label, path, actor='admin', body=None):
        method = 'POST' if actor == 'public' else 'GET'
        self.current_step = label
        self.guard(method, path, body, actor)
        status, value = self.clients[actor].raw(method, path, body)
        self.saved['observations'].append({'label': label, 'at': now(), 'method': method,
                                           'path': path, 'status': status, 'response': value})
        self.save()
        assert status == 200, label + ': unexpected HTTP ' + str(status)
        return value

    def check(self, label, condition):
        self.current_step = label
        self.saved['checks'][label] = {'passed': bool(condition), 'at': now()}
        self.save()
        assert condition, label

    def card_path(self, card_id):
        return self.scope + '/cards/' + card_id

    def qso_path(self, qso_id):
        return self.scope + '/qsos/' + qso_id

    def stock(self, label, occupied):
        result = self.step(label, 'GET', self.scope + '/cardbatches/' + self.fixture['batchId'])
        self.check(label + '-exact-counts', result['totalQuantity'] == result['initialAvailable'] == 3
            and result['occupied'] == result['qslOccupied'] == occupied
            and result['onlineEyeballOccupied'] == result['offlineEyeballOccupied'] == 0
            and result['available'] == 3 - occupied and not result['anomaly'])
        return result

    def run(self):
        if self.saved['completed']:
            self.readback()
            return
        fixture = self.fixture
        task_path = self.scope + '/card-builds/' + fixture['taskId']
        task = self.step('restored-build-task', 'GET', task_path)
        items = self.step('restored-build-items', 'GET', task_path + '/items?page=1&size=20')
        by_number = {item['number']: item for item in items['items']}
        self.check('two-created-one-skipped', task['state'] == 'COMPLETED' and items['total'] == 3
            and set(by_number) == {1, 2, 3}
            and by_number[1]['state'] == by_number[2]['state'] == 'CREATED'
            and by_number[3]['state'] == 'SKIPPED'
            and by_number[1]['cardId'] == fixture['expectedCardId']
            and by_number[2]['qsos'][0]['qsoId'] == fixture['evidence']['secondQsoId'])
        first_path = self.card_path(fixture['expectedCardId'])
        second_path = self.card_path(by_number[2]['cardId'])
        first = self.step('first-restored-card', 'GET', first_path)
        second = self.step('second-restored-card', 'GET', second_path)
        self.check('restored-card-bindings', first['batchId'] == second['batchId'] == fixture['batchId']
            and first['stage'] == second['stage'] == 'CREATION'
            and first['currentQsoIds'] == [fixture['qsoId']]
            and second['currentQsoIds'] == [fixture['evidence']['secondQsoId']])
        self.stock('stock-before-core', 2)
        qso = self.step('first-qso-before-edit', 'GET', self.qso_path(fixture['qsoId']))

        self.step('operator-cannot-read-card', 'GET', second_path, actor='operator', expected=(403,))
        self.step('operator-cannot-read-qso', 'GET', self.qso_path(fixture['qsoId']),
                  actor='operator', expected=(403,))
        self.step('operator-cannot-complete-card', 'POST', second_path + '/complete',
                  {'version': second['version'], 'method': 'HANDWRITTEN'}, actor='operator', expected=(403,))
        unchanged = self.step('card-after-denied-action', 'GET', second_path)
        self.check('permission-denial-preserves-card', unchanged == second)

        edit = {field: qso[field] for field in QSO_FIELDS}
        edit.update(version=qso['version'], qth=CORRECTED_QTH,
                    confirmFrequencyConflict=False, confirmIncomplete=True)
        edited = self.step('correct-original-qso', 'PUT', self.qso_path(fixture['qsoId']), edit)
        first_after = self.step('first-card-after-qso-correction', 'GET', first_path)
        self.check('qso-and-original-card-snapshot-independent', edited['qth'] == CORRECTED_QTH
            and qso['qth'] != CORRECTED_QTH and first_after == first
            and first_after['qsoSnapshots'][0]['qth'] != CORRECTED_QTH)

        made = self.step('handwrite-restored-card', 'POST', second_path + '/complete',
                         {'version': second['version'], 'method': 'HANDWRITTEN'})
        self.check('handwritten-card-preserves-snapshot', made['stage'] == 'MADE'
            and made['production']['method'] == 'HANDWRITTEN'
            and made['qsoSnapshots'] == second['qsoSnapshots'])
        parcel_command = {'route': 'DIRECT', 'bureauId': None, 'bureauVersion': None,
            'recipient': 'M7-04恢复后收件人', 'addressLine1': '北京市海淀区',
            'addressLine2': 'M7-04人工核对本次详细地址',
            'postalCode': None, 'country': None, 'phone': None,
            'groups': [{'callsignId': fixture['callsignId'],
                        'recipientCallsign': made['qsoSnapshots'][0]['call'], 'email': None,
                        'cards': [{'cardId': made['cardId'], 'cardVersion': made['version']}]}]}
        parcel = self.step('create-single-card-parcel', 'POST', self.scope + '/parcels',
                           parcel_command, expected=(201,), request_id=True)
        parcel_path = self.scope + '/parcels/' + parcel['parcelId']
        dispatched = self.step('dispatch-restored-card', 'POST', parcel_path + '/dispatch',
                               {'version': parcel['version'], 'method': 'POST', 'trackingNumber': None})
        self.check('dispatch-retains-single-confirmation-group', dispatched['dispatch']['method'] == 'POST'
            and len(dispatched['groups']) == 1 and dispatched['groups'][0]['cardIds'] == [made['cardId']])
        group = dispatched['groups'][0]
        link = self.step('read-private-receipt-link', 'GET', parcel_path + '/receipt-link?'
                         + urlencode({'groupId': group['groupId']}))
        parcel_id, group_id, token = link['path'].split('#', 1)[1].split('/')
        assert parcel_id == parcel['parcelId'] and group_id == group['groupId'] and token
        capability = {'parcelId': parcel_id, 'groupId': group_id, 'token': token}
        if 'capability' in self.saved:
            assert self.saved['capability'] == capability
        else:
            self.saved['capability'] = capability
            self.save()
        public_before = self.step('public-view-before-confirmation', 'POST', PUBLIC + '/view',
                                  capability, actor='public')
        self.check('public-receipt-is-scoped-and-unconfirmed', public_before['confirmedAt'] is None
            and set(public_before) == {'senderCallsign', 'recipientCallsign', 'cards', 'confirmedAt', 'hasSubsequentShipment'}
            and [card['cardId'] for card in public_before['cards']] == [made['cardId']]
            and all(set(card) == {'cardId', 'qsos', 'type', 'exchangeDate', 'exchangeTime'}
                    and all(set(qso) == {'qsoDate', 'mode', 'band'} for qso in card['qsos'])
                    for card in public_before['cards']))
        confirmed = self.step('public-confirmation', 'POST', PUBLIC + '/confirm',
                              {**capability, 'acknowledgement': 'ALL_RECEIVED'}, actor='public')
        confirmed_parcel = self.step('parcel-after-confirmation', 'GET', parcel_path)
        self.check('whole-group-confirmation-recorded', confirmed['confirmedAt'] is not None
            and confirmed_parcel['groups'][0]['receipt']['at'] == confirmed['confirmedAt'])
        self.stock('stock-after-confirmation', 2)
        current_card = self.step('card-before-void', 'GET', second_path)
        voided = self.step('void-confirmed-card', 'POST', second_path + '/void',
                           {'version': current_card['version'], 'reason': VOID_REASON})
        self.check('void-ends-current-qso-without-releasing-stock', voided['voiding']['reason'] == VOID_REASON
            and not voided['released'] and not voided['currentQsoIds']
            and voided['qsoSnapshots'] == second['qsoSnapshots']
            and voided['production'] == made['production'])
        self.stock('stock-after-void', 2)
        parcel_after_void = self.step('parcel-after-void', 'GET', parcel_path)
        public_after_void = self.step('public-receipt-after-void', 'POST', PUBLIC + '/view', capability, actor='public')
        self.check('void-preserves-dispatch-and-public-confirmation', parcel_after_void == confirmed_parcel
                   and public_after_void == confirmed)
        target_qso = self.step('replacement-qso', 'GET', self.qso_path(fixture['evidence']['secondQsoId']))
        design = self.step('replacement-design', 'GET', self.scope + '/carddesigns/' + second['cardDesignId'])
        batch = self.stock('stock-before-replacement', 2)
        replacement = self.step('create-replacement-card', 'POST', self.scope + '/cards',
            {'batchId': fixture['batchId'], 'qsoIds': [target_qso['qsoId']],
             'qsoVersions': {target_qso['qsoId']: target_qso['version']},
             'designVersion': design['version'], 'batchVersion': batch['version']},
            expected=(201,), request_id=True)
        self.check('replacement-has-new-identity-and-current-relation', replacement['cardId'] not in (
            first['cardId'], second['cardId']) and replacement['stage'] == 'CREATION'
            and replacement['currentQsoIds'] == [target_qso['qsoId']]
            and replacement['qsoSnapshots'] == second['qsoSnapshots'])
        final_stock = self.stock('stock-after-replacement', 3)
        self.saved['expected'] = {'firstCard': first, 'firstQso': edited, 'voidedCard': voided,
                                  'replacement': replacement, 'parcel': confirmed_parcel,
                                  'stock': final_stock, 'publicReceipt': confirmed}
        self.save()
        self.readback()
        self.saved['completed'] = True
        self.saved['completedAt'] = now()
        self.saved.pop('failure', None)
        self.save()

    def readback(self):
        expected = self.saved['expected']
        current = {
            'firstCard': self.read_now('readback-original-card', self.card_path(expected['firstCard']['cardId'])),
            'firstQso': self.read_now('readback-edited-qso', self.qso_path(expected['firstQso']['qsoId'])),
            'voidedCard': self.read_now('readback-voided-card', self.card_path(expected['voidedCard']['cardId'])),
            'replacement': self.read_now('readback-replacement', self.card_path(expected['replacement']['cardId'])),
            'parcel': self.read_now('readback-confirmed-parcel', self.scope + '/parcels/' + expected['parcel']['parcelId']),
            'stock': self.read_now('readback-stock', self.scope + '/cardbatches/' + self.fixture['batchId']),
            'publicReceipt': self.read_now('readback-public-receipt', PUBLIC + '/view',
                                           actor='public', body=self.saved['capability']),
        }
        for key, value in expected.items():
            self.check('final-' + key + '-unchanged', current[key] == value)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=('run', 'readback'))
    args = parser.parse_args()
    regression = Regression()
    try:
        if args.mode == 'run':
            regression.run()
        else:
            assert regression.saved['completed'], 'finish the core workflow before readback'
            regression.readback()
    except Exception as error:
        regression.saved['failure'] = {'step': regression.current_step, 'errorType': type(error).__name__,
                                       'message': str(error), 'at': now()}
        regression.save()
        print('FAIL M7-04 core:', regression.current_step, type(error).__name__, flush=True)
        raise SystemExit(1) from None
    print(json.dumps({'passed': True, 'completed': regression.saved['completed'],
                      'checks': len(regression.saved['checks']), 'steps': len(regression.saved['steps']),
                      'finalOccupied': regression.saved['expected']['stock']['occupied']}), flush=True)


if __name__ == '__main__':
    main()
