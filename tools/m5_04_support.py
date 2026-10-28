"""Shared isolated-8091 fixture and evidence helpers for M5-04 checks.

Full request/response bodies remain in ignored .dev. Public evidence contains
only check labels, HTTP statuses and counters. No credentials or cookies are
copied into fixture, trace, or public evidence files.
"""

from contextlib import redirect_stdout
from datetime import datetime, timezone
import io
import json
import re
from urllib.parse import urlencode
import uuid

from m0_smoke import API, BASE, ROOT, STATE, STORE, request
from m5_03_smoke import write_json


class Fixture:
    def __init__(self, mode, run):
        assert mode in ('smoke', 'readback')
        assert re.fullmatch('[a-z0-9-]+', run), 'invalid run tag'
        self.mode, self.run = mode, run
        self.file = ROOT / '.dev' / f'm5-04-{run}-fixture.json'
        self.checks, self.trace = [], []
        self.step = 'initialize isolated fixture'
        state = self.read(STATE)
        source = self.read(ROOT / '.dev/m2-03-fixture.json')
        assert state['base'] == source['base'] == BASE == 'http://127.0.0.1:8091'
        self.owner, self.operator, self.admin = source['users']['owner'], source['users']['operator'], state['admin']
        if mode == 'smoke':
            assert not self.file.exists(), 'cannot reuse a previous fixture'
            self.saved = {'base': BASE, 'complete': False, 'scopes': [], 'targets': [], 'auditIds': [],
                          'auditDates': [datetime.now(timezone.utc).date().isoformat()]}
            self.save()
        else:
            self.saved = self.read(self.file)
            assert self.saved['base'] == BASE and self.saved['complete'], 'incomplete fixture cannot be read back'
        # Warm sessions sequentially before any concurrent business requests.
        with redirect_stdout(io.StringIO()):
            for user in ((self.owner, self.operator, self.admin) if mode == 'smoke' else (self.owner,)):
                status, _ = request('GET', API + '/instances', user=user)
                assert status == 200, 'native session could not read instances'

    @staticmethod
    def read(path):
        return json.loads(path.read_text(encoding='utf-8'))

    def save(self):
        write_json(self.file, self.saved)

    def base(self, index=0):
        return API + '/instances/' + self.saved['scopes'][index]

    def path(self, resource, object_id=None, index=0):
        return self.base(index) + '/' + resource + ('/' + object_id if object_id else '')

    def check(self, condition, label):
        self.checks.append({'check': label, 'passed': bool(condition)})
        assert condition, label
        print('PASS:', label, flush=True)

    def call(self, method, target, body=None, user=None, statuses=(200,), label='M504 HTTP'):
        assert target.startswith('/') and not target.startswith('//'), 'only local API paths permitted'
        if method != 'GET':
            assert self.mode == 'smoke', 'readback permits GET requests only'
            local = any(target.startswith(API + '/instances/' + iid + '/') for iid in self.saved['scopes'])
            creating = (method == 'POST' and target == API + '/instances' and body
                        and body.get('callsign') == 'BI1M504')
            governance = any(target == API + '/instance-governance/' + iid + '/block'
                             for iid in self.saved['scopes'])
            raw_denied = target.startswith(STORE + '/') and statuses == (403,)
            assert local or creating or governance or raw_denied, 'write outside dedicated fixture refused'
        with redirect_stdout(io.StringIO()):
            status, result = request(method, target, body, user=user or self.owner)
        self.trace.append({'method': method, 'path': target, 'status': status, 'request': body,
                           'response': result, 'label': label})
        self.checks.append({'check': label, 'status': status, 'passed': status in statuses})
        if status not in statuses:
            raise AssertionError(label + ': unexpected HTTP status ' + str(status))
        print('PASS:', label, flush=True)
        return result

    def create_instance(self):
        result = self.call('POST', API + '/instances', {'requestId': str(uuid.uuid4()), 'callsign': 'BI1M504'},
                           statuses=(201,), label='create dedicated M504 instance')
        self.saved['scopes'].append(result['callsignId'])
        self.saved.setdefault('instances', []).append(result)
        self.save()
        return result

    def remember(self, resource, object_id, audit=True, index=0):
        target = self.path(resource, object_id, index)
        if target not in self.saved['targets']:
            self.saved['targets'].append(target)
        if audit and object_id not in self.saved['auditIds']:
            self.saved['auditIds'].append(object_id)
        self.save()

    def audits(self, object_id):
        rows = []
        dates = sorted(set(self.saved['auditDates'] + [datetime.now(timezone.utc).date().isoformat()]))
        for date in dates:
            page = 1
            while True:
                target = self.base() + '/audit?' + urlencode({'from': date, 'to': date, 'objectId': object_id,
                                                             'page': page, 'size': 100})
                result = self.call('GET', target, label='read instance-filtered M504 business audit')
                rows.extend(result['items'])
                if page * 100 >= result['total']:
                    break
                page += 1
        self.check(all(row['objectId'] == object_id for row in rows), 'audit filter contains only selected object')
        self.check(len(rows) == len({row['id'] for row in rows}), 'audit event identities remain unique')
        return [row for row in rows if row['action'] != 'READ_CONTENT']

    def freeze(self):
        self.saved['snapshot'] = {target: self.call('GET', target, label='freeze complete M504 response')
                                  for target in self.saved['targets']}
        self.saved['audits'] = {object_id: self.audits(object_id) for object_id in self.saved['auditIds']}
        self.saved['complete'] = True
        self.save()

    def readback(self):
        assert self.mode == 'readback'
        for target, previous in self.saved['snapshot'].items():
            current = self.call('GET', target, label='read frozen M504 response after actual restart')
            self.check(current == previous, 'business content, versions and relations survive actual restart')
        for object_id, previous in self.saved['audits'].items():
            current = {row['id']: row for row in self.audits(object_id)}
            self.check(all(current.get(row['id']) == row for row in previous),
                       'original audit actor, UTC time and event identity survive actual restart')

    def finish(self, passed, error=None):
        if error is not None:
            self.checks.append({'check': 'failure during ' + self.step, 'passed': False,
                                'errorType': type(error).__name__})
            if self.mode == 'smoke':
                self.saved['failure'] = {'step': self.step, 'type': type(error).__name__, 'message': str(error)}
                self.save()
            print('FAIL:', self.step, type(error).__name__, flush=True)
        stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
        write_json(ROOT / '.dev' / f'm5-04-{self.run}-{self.mode}-{stamp}.json',
                   {'passed': passed, 'trace': self.trace})
        evidence = ROOT / 'docs/delivery/evidence' / f'm5-04-http-{self.mode}-{self.run}.json'
        if evidence.exists():
            evidence = evidence.with_name(evidence.stem + '-' + stamp + '.json')
        write_json(evidence, {'mode': self.mode, 'passed': passed, 'checkCount': len(self.checks),
                             'passedCheckCount': sum(row['passed'] for row in self.checks), 'checks': self.checks})
