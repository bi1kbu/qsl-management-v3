"""Ordinary rc.31 public-application HTTP checks on the guarded FUT-08 8096 site.

Run phases in order (prepare, submit, review, expiry-source, quota-proposal, snapshot).
After snapshot, the operator restarts the same rc.31 container and runs readback.
Do not change these fixture cards or applications between phases. Public requests
share the host-resolved source quota with browser visits; pause other public writes.
The self-test command uses only in-memory fixtures and never inspects Docker or HTTP.
No SMTP configuration, verification-code send, login, deployment,
restart, cleanup or IP spoofing is performed. The administrator must already have a
saved fut08_env cookie. All fixture input is synthetic; private state contains access
tokens and must never be published. Evidence contains only explicitly chosen facts.
"""

import argparse
import copy
from datetime import datetime, timedelta, timezone
import http.cookiejar
import json
import re
import secrets
import time
import urllib.request
import uuid

from fut08_env import (API, CONSOLE, CREDENTIALS, PLUGIN, PRIVATE, Client,
                       NoRedirect, read, target, write)


PUBLIC = '/apis/api.qsl.halo.run/v1alpha1'
VERSION = '3.0.0-rc.31'
STATE = PRIVATE / 'public-http-state.private.json'
EVIDENCE = PRIVATE / 'public-http-evidence.private.json'
PHASES = ('prepare', 'submit', 'review', 'expiry-source', 'quota-proposal', 'snapshot', 'readback')
QSO_FIELDS = {'stationCallsign', 'call', 'qsoDate', 'timeOn', 'mode', 'band', 'freq', 'qth'}
PROGRESS_FIELDS = {'stationCallsign', 'call', 'kind', 'submittedAt', 'choices', 'state',
                   'reviewedAt', 'processing', 'correctionDeadline', 'rejectionReason',
                   'correctionInstructions', 'cards'}
CHOICE_FIELDS = {'name', 'designVersion', 'qsoCount', 'eyeballCardCount'}
ITEM_FIELDS = {'number', 'designName', 'designVersion', 'qsoCount', 'state', 'endReason',
               'stage', 'delivery', 'released'}


def now():
    return datetime.now(timezone.utc)


def key():
    return str(uuid.uuid4())


def compact(value):
    """Stored nested records may omit optional null fields; their meaning is unchanged."""
    if isinstance(value, dict):
        return {name: compact(item) for name, item in value.items() if item is not None}
    if isinstance(value, list):
        return [compact(item) for item in value]
    return value


class CheckFailed(RuntimeError):
    """Messages contain fixed check labels, never response bodies or credentials."""


class ResponseHeaders(urllib.request.BaseHandler):
    def __init__(self):
        self.headers = {}

    def http_response(self, request, response):
        self.headers = {name.lower(): value for name, value in response.headers.items()}
        return response


def attach_headers(client):
    capture = ResponseHeaders()
    client.opener = urllib.request.build_opener(
        urllib.request.HTTPCookieProcessor(client.jar), NoRedirect(), capture)
    client.capture = capture
    return client


def existing_admin():
    account = read(CREDENTIALS)['admin']
    if not re.fullmatch(r'[a-z0-9-]+', account['name']):
        raise CheckFailed('invalid-administrator-cookie-name')
    client = Client()
    client.user = account
    client.jar = http.cookiejar.LWPCookieJar(str(PRIVATE / (account['name'] + '.cookies')))
    # Do not log in here: a native login can itself trigger a new-device email.
    client.jar.load(ignore_discard=True, ignore_expires=False)
    attach_headers(client)
    status, value = client.raw('GET', CONSOLE + '/users/-')
    if status != 200 or value.get('user', {}).get('metadata', {}).get('name') != account['name']:
        raise CheckFailed('existing-administrator-session-required')
    return client


def smtp_disabled(admin):
    """Halo 2.23.2's native notifier store; keep all configuration in memory only."""
    status, value = admin.raw('GET', '/api/v1alpha1/secrets/notifier-setting-secret')
    if status == 404:
        return 'not-configured'
    if status != 200 or not isinstance(value, dict):
        raise CheckFailed('cannot-confirm-mail-sender-disabled')
    data = value.get('stringData')
    if data is None:
        return 'not-configured'
    if not isinstance(data, dict):
        raise CheckFailed('invalid-notifier-store')
    raw = data.get('default-email-notifier.json')
    if raw is None:
        return 'not-configured'
    config = json.loads(raw)
    if not isinstance(config, dict):
        raise CheckFailed('invalid-notifier-configuration')
    sender = config.get('sender')
    if sender is None:
        return 'not-configured'
    if not isinstance(sender, dict):
        raise CheckFailed('invalid-mail-sender-configuration')
    enabled = sender.get('enable', False)
    if type(enabled) is not bool or enabled:
        raise CheckFailed('mail-sender-enabled-or-ambiguous-abort')
    return 'disabled'


class Run:
    def __init__(self, phase):
        self.phase = phase
        self.last_check = 'environment-guard'
        self.last_status = None
        environment, container = target()
        if environment.get('version') != VERSION or environment.get('probe') is not False:
            raise CheckFailed('ordinary-rc31-required')
        self.environment = environment
        self.boot = container['State']['StartedAt']
        self.admin = existing_admin()
        self.anon = attach_headers(Client())
        status, plugin = self.admin.raw('GET', PLUGIN)
        if (status != 200 or plugin.get('spec', {}).get('version') != VERSION
                or plugin.get('status', {}).get('phase') != 'STARTED'):
            raise CheckFailed('running-ordinary-rc31-required')
        mail = smtp_disabled(self.admin)
        self.state = read(STATE) if STATE.exists() else {
            'runId': environment['runId'], 'version': VERSION, 'fixtureId': secrets.token_hex(4),
            'completed': [], 'requests': {}, 'fixtures': {}, 'applications': {}, 'rates': {}}
        if self.state['runId'] != environment['runId'] or self.state['version'] != VERSION:
            raise CheckFailed('fixture-target-mismatch')
        self.report = read(EVIDENCE) if EVIDENCE.exists() else {
            'runId': environment['runId'], 'version': VERSION, 'base': environment['base'],
            'checks': [], 'phases': {}, 'mail': mail,
            'limitations': ['SMTP transport and delivery are deliberately untested',
                            'Restart is performed separately by the operator',
                            'Original-runner interruption is not fault-injected']}
        if self.report['runId'] != environment['runId']:
            raise CheckFailed('evidence-target-mismatch')
        self.save()

    def save(self):
        write(STATE, self.state)
        write(EVIDENCE, self.report)

    def check(self, label, condition):
        self.last_check = label
        if not condition:
            raise CheckFailed(label)
        self.report['checks'].append({'phase': self.phase, 'check': label, 'passed': True})
        self.save()

    def call(self, label, method, path, data=None, expected=(200,), public=False,
             rate=None, no_store=False):
        self.last_check = label
        if rate:
            self.throttle(rate)
        if method not in ('GET', 'HEAD'):
            smtp_disabled(self.admin)
        client = self.anon if public else self.admin
        client.capture.headers = {}
        status, value = client.raw(method, path, data)
        self.last_status = status
        self.report.setdefault('http', []).append(
            {'phase': self.phase, 'check': label, 'method': method, 'status': status})
        self.check(label + '-status', status in expected)
        if no_store:
            self.check(label + '-no-store', 'no-store' in client.capture.headers.get('cache-control', ''))
        return value

    def throttle(self, category):
        limit = {'query': 30, 'write': 5}[category]
        while True:
            current = time.time()
            recent = [stamp for stamp in self.state['rates'].get(category, []) if stamp > current - 61]
            if len(recent) < limit:
                self.state['rates'][category] = recent + [current]
                self.save()
                return
            delay = min(60, max(0.1, recent[0] + 61 - current))
            print('WAIT public ' + category + ' rate window: ' + str(round(delay, 1)) + ' seconds', flush=True)
            time.sleep(delay)

    def command(self, name, factory):
        if name not in self.state['requests']:
            self.state['requests'][name] = factory()
            self.save()
        return copy.deepcopy(self.state['requests'][name])

    def fixture(self, name, factory):
        if name not in self.state['fixtures']:
            self.state['fixtures'][name] = factory()
            self.save()
        return self.state['fixtures'][name]

    def scope(self, other=False):
        name = 'other-instance' if other else 'instance'
        return API + '/instances/' + self.state['fixtures'][name]['callsignId']

    def scope_id(self):
        return self.state['fixtures']['instance']['callsignId']

    def prepare(self):
        for name, call in (('instance', 'BI1TST'), ('other-instance', 'BI2TST')):
            self.fixture(name, lambda name=name, call=call: self.call(name, 'POST', API + '/instances',
                self.command(name, lambda: {'requestId': key(), 'callsign': call}), expected=(201,)))
        settings = self.call('read-initial-settings', 'GET', self.scope() + '/application-settings')
        self.call('open-both-application-types-without-verification', 'PUT', self.scope() + '/application-settings',
                  {'version': settings['version'], 'eyeballEnabled': True, 'qslEnabled': True,
                   'maxEyeballDesigns': 2, 'verifyEmailEnabled': False})
        for name, eyeball, total in (('main-design', True, 30), ('other-design', True, 10),
                                     ('quota-design', False, 1)):
            body = self.command(name, lambda name=name, eyeball=eyeball, total=total: {
                'requestId': key(), 'name': 'F08-' + self.state['fixtureId'] + '-' + name,
                'usages': {'qsl': True, 'eyeballOnline': eyeball, 'eyeballOffline': eyeball}, 'designVersion': 'HTTP合成版', 'enabled': True,
                'qsoCapacity': 1, 'totalQuantity': total})
            self.fixture(name, lambda name=name, body=body: self.call(name, 'POST', self.scope() + '/carddesigns',
                                                                       body, expected=(201,)))
        for number in range(6):
            name = 'qso-' + str(number)
            body = self.command(name, lambda number=number: {
                'requestId': key(), 'qsoDate': now().date().isoformat(), 'timeOn': f'08:{number:02}:00',
                'stationCallsign': 'BI1TST', 'call': 'BG0TST/P', 'mode': 'SSB', 'band': '20m', 'freq': '14.25',
                'myCity': 'PRIVATE_F08_MY_CITY', 'address': 'PRIVATE_F08_QSO_ADDRESS',
                'qth': None if number == 0 else '合成公开城市',
                'activityId': self.state['fixtures']['instance']['defaultActivity']['activityId']})
            self.fixture(name, lambda name=name, body=body: self.call(name, 'POST', self.scope() + '/qsos',
                                                                       body, expected=(201,)))
        self.report['fixture'] = {
            'callsignId': self.scope_id(),
            'otherCallsignId': self.state['fixtures']['other-instance']['callsignId'],
            'cardDesignIds': [self.state['fixtures'][name]['cardDesignId']
                              for name in ('main-design', 'other-design', 'quota-design')],
            'qsoCount': 6}
        for kind in ('QSL', 'EYEBALL'):
            value = self.call('anonymous-open-' + kind, 'POST', PUBLIC + '/public-applications/entry',
                              {'callsignId': self.scope_id(), 'kind': kind}, public=True, rate='query', no_store=True)
            self.check('verification-off-' + kind, value['verificationRequired'] is False)

    def public(self, label, route, data, expected=(200,), write_request=False):
        return self.call(label, 'POST', PUBLIC + route, data, expected=expected, public=True,
                         rate='write' if write_request else 'query', no_store=True)

    def design_ref(self, name, kind):
        page = self.public('design-list-' + name + '-' + kind, '/public-applications/designs',
                           {'callsignId': self.scope_id(), 'kind': kind})
        self.check('design-projection-whitelist', set(page) == {'items'} and all(
            set(item) == {'ref', 'name', 'version', 'capacity', 'image', 'available'}
            and (item['image'] is None or set(item['image']) == {'url', 'unavailableReason'})
            for item in page['items']))
        matches = [item for item in page['items'] if item['name'] == self.state['fixtures'][name]['name']]
        self.check('selected-design-present', len(matches) == 1)
        return matches[0]['ref']

    def qsos(self, call=' bg0tst/p '):
        page = self.public('public-qso-query', '/public-applications/qsos',
                           {'callsignId': self.scope_id(), 'call': call, 'page': 1, 'size': 100})
        self.check('qso-projection-whitelist', set(page) == {'items', 'page', 'size', 'total'} and all(
            set(item) == {'ref', 'fields', 'canApply', 'reason'}
            and set(item['fields']) == QSO_FIELDS for item in page['items']))
        self.check('qso-private-fields-excluded', 'PRIVATE_F08_' not in json.dumps(page))
        return page

    def input(self, name, kind, numbers=(), design='main-design', call=None, delivery=None):
        def make():
            ref = self.design_ref(design, kind)
            if kind == 'QSL':
                page = self.qsos()
                by_minute = {item['fields']['timeOn'][:5]: item['ref'] for item in page['items']}
                selections = [{'qsoRef': by_minute[f'08:{number:02}'], 'designRef': ref} for number in numbers]
            else:
                selections = [{'qsoRef': None, 'designRef': ref}]
            return {'callsignId': self.scope_id(), 'verificationProof': None, 'application': {
                'requestId': key(), 'progressToken': secrets.token_urlsafe(32), 'kind': kind,
                'call': call or (' bg0tst/p ' if kind == 'QSL' else 'BG0EYE/P'), 'selections': selections,
                'delivery': delivery or self.direct('ORIGINAL'),
                'email': 'f08-' + self.state['fixtureId'] + '-' + name + '@example.invalid',
                'message': 'PRIVATE_F08_APPLICATION_NOTE'}}
        return self.command('application-' + name, make)

    @staticmethod
    def direct(suffix):
        return {'route': 'DIRECT', 'contact': {'recipient': 'PRIVATE_F08_RECIPIENT_' + suffix,
                'address': 'PRIVATE_F08_ADDRESS_' + suffix, 'country': '合成地区',
                'postalCode': None, 'phone': None}, 'bureauId': None, 'proposedBureau': None}

    def submit_app(self, name, body):
        receipt = self.public('submit-' + name, '/public-applications/submit', body, write_request=True)
        self.check('submission-completed-' + name,
                   receipt['state'] == 'PENDING' and receipt['preparationPending'] is False
                   and receipt['auditPending'] is False)
        self.state['applications'][name] = {'id': receipt['applicationId'], 'input': body, 'receipt': receipt}
        self.save()
        return receipt

    def app_path(self, name):
        return self.scope() + '/applications/' + self.state['applications'][name]['id']

    def detail(self, name):
        return self.call('detail-' + name, 'GET', self.app_path(name), no_store=True)

    def progress(self, name):
        application = self.state['applications'][name]
        value = self.public('progress-' + name, '/application-progress/view', {
            'applicationId': application['id'], 'token': application['input']['application']['progressToken']})
        self.check('progress-projection-whitelist-' + name, set(value) == PROGRESS_FIELDS
                   and all(set(choice) == CHOICE_FIELDS for choice in value['choices'])
                   and all(set(item) == ITEM_FIELDS for item in value['cards']))
        self.check('progress-private-values-excluded-' + name,
                   'PRIVATE_F08_' not in json.dumps(value) and '@example.invalid' not in json.dumps(value)
                   and application['input']['application']['progressToken'] not in json.dumps(value))
        return value

    def stock(self, design, occupied, reserved):
        fixture = self.state['fixtures'][design]
        baseline = self.state['stockBaseline'][design]
        occupied += baseline['occupied']
        reserved += baseline['reserved']
        page = self.call('stock-' + design, 'GET', self.scope() + '/stock-summary?cardDesignId=' + fixture['cardDesignId'])
        self.check('stock-one-design-' + design, len(page['items']) == 1)
        item = page['items'][0]
        self.check('stock-derived-' + design, (item['totalQuantity'], item['occupied'], item['reserved'],
            item['available'], item['creatable'], item['anomaly']) == (
                fixture['totalQuantity'], occupied, reserved, fixture['totalQuantity'] - occupied - reserved,
                fixture['totalQuantity'] - occupied - reserved, False))
        self.report.setdefault('stock', []).append({'phase': self.phase, 'design': design,
            **{field: item[field] for field in ('totalQuantity', 'occupied', 'reserved', 'available', 'creatable', 'anomaly')}})
        self.save()
        return item

    def reject(self, name, reason='合成验证：工作人员拒绝原因申请人可见'):
        detail = self.detail(name)
        self.call('reject-' + name, 'POST', self.app_path(name) + '/reject',
                  {'version': detail['summary']['version'], 'reason': reason}, no_store=True)
        self.check('rejected-' + name, self.detail(name)['summary']['state'] == 'REJECTED')
        self.check('public-rejection-reason-' + name, self.progress(name)['rejectionReason'] == reason)

    def approve(self, name, expected=(200,)):
        detail = self.detail(name)
        return self.call('approve-' + name, 'POST', self.app_path(name) + '/approve',
                         {'version': detail['summary']['version']}, expected=expected, no_store=True)

    def wait_state(self, name, state, timeout=100):
        until = time.monotonic() + timeout
        while True:
            value = self.detail(name)
            if value['summary']['state'] == state and not value['summary']['auditPending']:
                return value
            if time.monotonic() >= until:
                raise CheckFailed('timed-out-waiting-for-' + name + '-' + state)
            time.sleep(2)

    def build(self, name, count):
        preview = self.call('build-preview-' + name, 'GET', self.app_path(name) + '/build', no_store=True)
        self.call('build-confirm-' + name, 'POST', self.app_path(name) + '/build',
                  {'version': preview['application']['version'],
                   'designVersions': {design['cardDesignId']: design['version'] for design in preview['designs']}},
                  no_store=True)
        until = time.monotonic() + 90
        while True:
            value = self.call('build-results-' + name, 'GET', self.app_path(name) + '/build', no_store=True)
            if value['state'] == 'COMPLETED':
                break
            self.check('build-not-paused-' + name, value['state'] == 'RUNNING')
            if time.monotonic() >= until:
                raise CheckFailed('build-completion-timeout-' + name)
            time.sleep(1)
        results = [item['result'] for item in value['items']]
        self.check('one-persisted-card-per-allocation-' + name, len(results) == count
                   and all(result and result['state'] == 'CREATED' for result in results)
                   and len({result['cardId'] for result in results}) == count)
        application = self.state['applications'][name]
        application['cardIds'] = [result['cardId'] for result in results]
        application['buildResults'] = results
        self.save()
        for card_id in application['cardIds']:
            card = self.call('built-card-readable-' + name, 'GET', self.scope() + '/cards/' + card_id)
            self.check('built-card-design-' + name,
                       card['cardDesignId'] == self.state['fixtures']['main-design']['cardDesignId'])
        progress = self.progress(name)
        self.check('progress-shows-actual-created-cards-' + name, len(progress['cards']) == count
                   and all(item['state'] == 'CREATED' for item in progress['cards']))

    def submit(self):
        if 'stockBaseline' not in self.state:
            baseline = {}
            for name in ('main-design', 'other-design', 'quota-design'):
                items = self.call('baseline-' + name, 'GET', self.scope() + '/stock-summary?cardDesignId='
                                  + self.state['fixtures'][name]['cardDesignId'])['items']
                self.check('baseline-single-valid-design-' + name, len(items) == 1 and not items[0]['anomaly'])
                baseline[name] = {field: items[0][field] for field in ('occupied', 'reserved')}
            self.state['stockBaseline'] = baseline
            self.report['stockBaseline'] = baseline
            self.save()
        page = self.qsos()
        self.check('full-call-trim-and-case', page['total'] == 6)
        first = next(item for item in page['items'] if item['fields']['timeOn'].startswith('08:00'))
        self.check('nullable-public-qth-is-explicit', first['fields']['qth'] is None)
        self.check('full-call-suffix-preserved', self.qsos('BG0TST')['total'] == 0)
        self.call('anonymous-console-denied', 'GET', self.scope() + '/applications',
                  expected=(401, 403), public=True)
        self.call('anonymous-raw-applications-denied', 'GET', '/apis/qsl-management-v3.bi1kbu.com/v1alpha1/cardapplications',
                  expected=(401, 403), public=True)
        qsl_input = self.input('qsl', 'QSL', (0, 1))
        eye_input = self.input('eye', 'EYEBALL')
        for name, body in (('qsl', qsl_input), ('eye', eye_input)):
            receipt = self.submit_app(name, body)
            replay = self.public('replay-' + name, '/public-applications/submit', body, write_request=True)
            self.check('same-request-same-application-' + name, replay['applicationId'] == receipt['applicationId'])
            self.progress(name)
        duplicate = self.input('duplicate-qso', 'QSL', (0,), design='other-design')
        self.public('duplicate-qso-different-design-rejected', '/public-applications/submit', duplicate,
                    expected=(409,), write_request=True)
        self.stock('main-design', 0, 3)
        self.stock('other-design', 0, 0)
        self.call('cross-instance-application-hidden', 'GET', self.scope(True) + '/applications/'
                  + self.state['applications']['qsl']['id'], expected=(404,), no_store=True)
        self.public('unknown-progress-token-hidden', '/application-progress/view',
                    {'applicationId': self.state['applications']['qsl']['id'], 'token': secrets.token_urlsafe(32)},
                    expected=(404,))

    def request_correction(self, name, deadline=None):
        detail = self.detail(name)
        body = self.command('correction-' + name, lambda: {'requestId': key(),
            'version': detail['summary']['version'], 'instructions': '合成验证：请补全收件资料（申请人可见）',
            'deadline': deadline})
        link = self.call('request-correction-' + name, 'POST', self.app_path(name) + '/request-correction', body,
                         no_store=True)
        self.state['applications'][name]['correctionLink'] = link
        self.save()
        return link

    @staticmethod
    def correction_access(link):
        return {field: link[field] for field in ('applicationId', 'correctionId', 'token')}

    def review(self):
        link = self.request_correction('eye')
        detail = self.detail('eye')
        history = detail['corrections'][-1]
        parse = lambda value: datetime.fromisoformat(value.replace('Z', '+00:00'))
        self.check('default-correction-deadline-seven-days',
                   parse(history['deadline']) - parse(history['requestedAt']) == timedelta(days=7))
        self.check('progress-shows-correction-instructions',
                   self.progress('eye')['correctionInstructions'] == history['instructions'])
        access = self.correction_access(link)
        invalid_access = {**access, 'token': self.state['applications']['eye']['input']['application']['progressToken']}
        self.public('progress-token-cannot-open-correction', '/application-correction/view', invalid_access,
                    expected=(404,))
        content = self.command('corrected-eye-content', lambda: {'requestId': key(),
            'delivery': self.direct('CORRECTED'), 'explanation': 'PRIVATE_F08_CORRECTION_EXPLANATION'})
        self.public('correction-cannot-change-fixed-email', '/application-correction/submit',
                    {'access': access, 'content': {**content, 'email': None}}, expected=(400,), write_request=True)
        self.public('accept-correction', '/application-correction/submit',
                    {'access': access, 'content': content}, write_request=True)
        corrected = self.detail('eye')
        self.check('valid-correction-restores-pending', corrected['summary']['state'] == 'PENDING')
        self.check('original-contact-and-fixed-email-retained',
                   compact(corrected['delivery']) == compact(content['delivery'])
                   and compact(corrected['originalDelivery']) == compact(self.state['applications']['eye']['input']['application']['delivery'])
                   and corrected['email'] == self.state['applications']['eye']['input']['application']['email'])
        self.public('replay-correction', '/application-correction/submit',
                    {'access': access, 'content': content}, write_request=True)
        repeated = self.detail('eye')
        self.check('correction-replay-does-not-rewrite-or-renotify',
                   repeated['summary']['version'] == corrected['summary']['version']
                   and repeated['notifications'] == corrected['notifications'])
        self.check('accepted-correction-stops-countdown', self.progress('eye')['correctionDeadline'] is None)
        self.reject('eye')
        self.stock('main-design', 0, 2)
        self.submit_app('eye-after-rejection', self.input('eye-after-rejection', 'EYEBALL'))
        self.reject('eye-after-rejection')
        self.approve('qsl')
        self.stock('main-design', 0, 2)
        self.build('qsl', 2)
        self.stock('main-design', 2, 0)

    def expiry_source(self):
        self.submit_app('expiry', self.input('expiry', 'QSL', (2,)))
        deadline = (now() + timedelta(seconds=10)).isoformat()
        link = self.request_correction('expiry', deadline)
        self.check('custom-correction-deadline', datetime.fromisoformat(link['deadline'].replace('Z', '+00:00'))
                   == datetime.fromisoformat(deadline))
        self.stock('main-design', 2, 1)
        expired = self.wait_state('expiry', 'REJECTED')
        self.check('deadline-rejection-has-history', expired['decision']['result'] == 'REJECTED'
                   and bool(expired['decision']['reason']))
        self.check('deadline-rejection-reason-public', self.progress('expiry')['rejectionReason'] == expired['decision']['reason'])
        self.stock('main-design', 2, 0)
        self.submit_app('source-change', self.input('source-change', 'QSL', (3,)))
        qso_id = self.state['fixtures']['qso-3']['qsoId']
        qso = self.call('source-qso-before-edit', 'GET', self.scope() + '/qsos/' + qso_id)
        fields = ('version', 'qsoDate', 'timeOn', 'stationCallsign', 'call', 'mode', 'band', 'freq',
                  'myCity', 'myGridsquare', 'qth', 'address', 'gridsquare', 'callSubject', 'myRig',
                  'myAntenna', 'myFeedline', 'txPwr', 'rig', 'antenna', 'feedline', 'rxPwr', 'details')
        edit = {field: qso[field] for field in fields}
        edit['qth'] = '合成公开城市已更正'
        self.call('edit-source-qso', 'PUT', self.scope() + '/qsos/' + qso_id, edit)
        rejected = self.wait_state('source-change', 'REJECTED')
        self.check('changed-source-rejection-reason-public',
                   self.progress('source-change')['rejectionReason'] == rejected['decision']['reason'])
        self.stock('main-design', 2, 0)

    def quota_proposal(self):
        first = self.input('quota-first', 'QSL', (4,), design='quota-design')
        second = self.input('quota-second', 'QSL', (5,), design='quota-design')
        self.submit_app('quota-first', first)
        self.stock('quota-design', 0, 1)
        self.public('quota-exhausted-at-submission', '/public-applications/submit', second,
                    expected=(409,), write_request=True)
        self.stock('quota-design', 0, 1)
        self.reject('quota-first')
        self.stock('quota-design', 0, 0)
        details = {'name': 'F08合成卡片局-' + self.state['fixtureId'], 'country': '合成地区',
                   'recipient': '合成中转收件人', 'address': '合成公开中转地址', 'postalCode': None,
                   'phone': None, 'email': 'bureau-' + self.state['fixtureId'] + '@example.invalid',
                   'instructions': '仅为HTTP验证资料'}
        delivery = {'route': 'PROPOSED_BUREAU', 'contact': None, 'bureauId': None, 'proposedBureau': details}
        self.submit_app('proposal', self.input('proposal', 'EYEBALL', call='BG0BUR/P', delivery=delivery))
        proposals = self.call('pending-proposal-list', 'GET', API + '/bureau-proposals?page=1&size=100')
        matches = [item for item in proposals['items']
                   if item['status']['applicationId'] == self.state['applications']['proposal']['id']]
        self.check('new-bureau-proposal-persisted', len(matches) == 1 and matches[0]['status']['state'] == 'PENDING')
        proposal = matches[0]
        self.state['proposalId'] = proposal['status']['id']
        self.save()
        self.approve('proposal', expected=(409,))
        self.call('approve-new-bureau', 'POST', API + '/bureau-proposals/' + proposal['status']['id'] + '/approve-new',
                  {'version': proposal['version'], 'details': details}, no_store=True)
        approved = self.call('approved-proposal-detail', 'GET', API + '/bureau-proposals/' + proposal['status']['id'])
        self.check('proposal-approved-and-linked-to-formal-bureau',
                   approved['status']['state'] == 'APPROVED' and bool(approved['status']['bureauId'])
                   and approved['status']['auditPending'] is False)
        self.state['bureauId'] = approved['status']['bureauId']
        self.save()
        directory = self.public('approved-bureau-public-directory', '/public-applications/bureaus',
            {'callsignId': self.scope_id(), 'kind': 'EYEBALL', 'query': details['name'], 'page': 1, 'size': 100})
        self.check('approved-bureau-is-publicly-selectable',
                   any(item['id'] == approved['status']['bureauId'] for item in directory['items']))
        self.approve('proposal')
        self.build('proposal', 1)
        self.stock('main-design', 3, 0)

    def snapshot(self):
        snapshot = {'boot': self.boot, 'applications': {}, 'stock': {}}
        for name, application in self.state['applications'].items():
            detail = self.detail(name)
            before = detail['summary']['version']
            progress = self.progress(name)
            after = self.detail(name)
            self.check('progress-does-not-write-application-' + name,
                       before == after['summary']['version'] and detail['notifications'] == after['notifications'])
            snapshot['applications'][name] = {'state': detail['summary']['state'], 'version': before,
                'progress': progress, 'notifications': detail['notifications'],
                'cardIds': application.get('cardIds', [])}
        snapshot['stock']['main-design'] = self.stock('main-design', 3, 0)
        snapshot['stock']['quota-design'] = self.stock('quota-design', 0, 0)
        self.state['snapshot'] = snapshot
        self.report['restartSnapshot'] = {'at': now().isoformat(), 'boot': self.boot,
            'applications': {name: {'state': value['state'], 'cards': len(value['cardIds'])}
                             for name, value in snapshot['applications'].items()}}
        self.save()

    def readback(self):
        saved = self.state['snapshot']
        self.check('operator-restarted-the-recorded-halo-container', saved['boot'] != self.boot)
        for name, previous in saved['applications'].items():
            detail = self.detail(name)
            self.check('persisted-application-and-no-notification-retry-' + name,
                       detail['summary']['state'] == previous['state']
                       and detail['summary']['version'] == previous['version']
                       and detail['notifications'] == previous['notifications'])
            self.check('persisted-public-progress-' + name, self.progress(name) == previous['progress'])
            for card_id in previous['cardIds']:
                card = self.call('persisted-card-' + name, 'GET', self.scope() + '/cards/' + card_id)
                self.check('persisted-card-design-' + name,
                           card['cardDesignId'] == self.state['fixtures']['main-design']['cardDesignId'])
        self.stock('main-design', 3, 0)
        self.stock('quota-design', 0, 0)
        self.report['restartReadback'] = {'beforeBoot': saved['boot'], 'afterBoot': self.boot,
                                        'applicationCount': len(saved['applications']), 'cardCount': 3}

    def execute(self):
        if self.phase in self.state['completed']:
            raise CheckFailed('phase-already-completed')
        index = PHASES.index(self.phase)
        if any(previous not in self.state['completed'] for previous in PHASES[:index]):
            raise CheckFailed('previous-phase-required')
        previous = self.report['phases'].get(self.phase)
        if previous:
            self.report.setdefault('phaseHistory', []).append({'phase': self.phase, **previous})
        self.report['phases'][self.phase] = {'status': 'RUNNING', 'startedAt': now().isoformat()}
        self.save()
        getattr(self, self.phase.replace('-', '_'))()
        self.state['completed'].append(self.phase)
        self.report['phases'][self.phase].update(status='PASSED', finishedAt=now().isoformat())
        self.save()
        print('PASS ' + self.phase + '; evidence: .dev/fut08/public-http-evidence.private.json')


def self_test():
    """Check the no-mail guard and nullable public projection without live I/O."""
    class Admin:
        def __init__(self, response):
            self.response = response

        def raw(self, method, path):
            if method != 'GET' or path != '/api/v1alpha1/secrets/notifier-setting-secret':
                raise AssertionError('guard must only read the exact native notifier secret')
            return self.response

    def configured(sender):
        return (200, {'stringData': {'default-email-notifier.json': json.dumps({'sender': sender})}})

    cases = [((404, {}), True), ((200, {}), True), (configured(None), True),
             (configured({}), True), (configured({'enable': False}), True),
             (configured({'enable': True}), False), (configured({'enable': 'false'}), False),
             ((403, {}), False), ((503, {}), False),
             ((200, {'stringData': {'default-email-notifier.json': '{bad-json'}}), False)]
    for response, allowed in cases:
        try:
            smtp_disabled(Admin(response))
            actual = True
        except (CheckFailed, ValueError, TypeError):
            actual = False
        if actual != allowed:
            raise AssertionError('mail sender guard case failed')
    run = object.__new__(Run)
    run.phase = 'self-test'
    run.state = {'fixtures': {'design': {'name': 'synthetic'}}}
    run.report = {'checks': []}
    run.save = lambda: None
    run.scope_id = lambda: 'scope'
    for image in (None, {'url': None, 'unavailableReason': 'not configured'}):
        run.public = lambda *args, image=image: {'items': [{'ref': 'opaque-reference', 'name': 'synthetic',
            'version': 'test', 'capacity': 1, 'image': image, 'available': 1}]}
        if run.design_ref('design', 'QSL') != 'opaque-reference':
            raise AssertionError('nullable public image case failed')
    print('PASS self-test: 10 mail guard cases and 2 nullable image cases; no live I/O')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('phase', choices=(*PHASES, 'self-test'))
    args = parser.parse_args()
    if args.phase == 'self-test':
        self_test()
        return 0
    run = None
    try:
        run = Run(args.phase)
        run.execute()
    except Exception as error:
        failure = {'phase': args.phase, 'at': now().isoformat(), 'exception': type(error).__name__,
                   'check': run.last_check if run else 'startup-guard',
                   'httpStatus': run.last_status if run else None}
        if run:
            run.report['phases'][args.phase] = {'status': 'FAILED', **failure}
            run.save()
        else:
            write(PRIVATE / 'public-http-startup-failure.private.json', failure)
        print('FAIL ' + args.phase + '; sanitized failure saved in .dev/fut08/*.private.json')
        return 1
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
