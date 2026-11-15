"""One-shot postal continuation checks on the approved 8097 migration copy.

Prepare only fixes two private card identities after completed-migration verification. Run
performs the recorded actions once; an interrupted attempt requires inspection, never a blind
rerun. No parcel, stock, source-object, configuration or email endpoint is called.
"""
import argparse
import copy
import json
import re
import uuid
from urllib.parse import quote, urlencode

import fut07_migration_live as live
import fut07_migration_verify as migration
import fut07_native_restore as native

PLAN = live.PRIVATE / 'postal-live-plan.json'
ATTEMPT = live.PRIVATE / 'postal-live-attempt.json'
API = '/apis/console.api.qsl.halo.run/v1alpha1/instances/'


def require(condition, code):
    native.require(condition, code)


def ready(label):
    require(re.fullmatch('[a-z0-9-]+', label or ''), 'INVALID_VERIFICATION_LABEL')
    report_path = live.PRIVATE / ('migration-verify-' + label + '.json')
    report = json.loads(report_path.read_text(encoding='utf-8'))
    require(report.get('runId') == live.RUN and report.get('summary', {}).get('passed') is True
            and report['summary'].get('stage') == 'completed-migration', 'PASSING_MIGRATION_REPORT_REQUIRED')
    current = migration.snapshot()
    baseline = json.loads(migration.BASELINE.read_text(encoding='utf-8'))
    summary, private = migration.check_result(current, baseline)
    require(summary.get('passed') is True, 'CURRENT_MIGRATION_BASELINE_FAILED')
    require(private['jobId'] == report['private']['jobId'], 'COMPLETED_JOB_CHANGED')
    return current, private, native.digest(report_path)


def cards(snapshot):
    return {entry['data']['metadata']['name']: entry['data'] for entry in snapshot['records'].values()
            if entry['data']['kind'] == 'Card'}


def frozen_card(card):
    result = copy.deepcopy(card)
    result['metadata'].pop('version', None)
    result.pop('postalDelivery', None)
    return result


def prepare(label):
    require(not PLAN.exists() and not ATTEMPT.exists(), 'POSTAL_PLAN_OR_ATTEMPT_ALREADY_EXISTS')
    before, checked, report_sha = ready(label)
    eligible = []
    for card_id, card in sorted(cards(before).items()):
        postal, spec = card.get('postalDelivery'), card['spec']
        if (postal is not None and postal.get('receipt') is None and not postal.get('recalls')
                and spec.get('stage') == 'MADE' and spec.get('released') is False
                and spec.get('deleted') is False and card.get('production') is not None
                and card.get('voiding') is None and card.get('pendingAudit') is None):
            eligible.append(card_id)
    require(len(eligible) >= 2, 'TWO_UNCONFIRMED_MIGRATED_POSTAL_CARDS_REQUIRED')
    plan = {'runId': live.RUN, 'at': native.stamp(), 'verificationLabel': label,
            'verificationSha256': report_sha, 'jobId': checked['jobId'],
            'callsignId': checked['targetDescriptor']['callsignId'],
            'selected': {'recall': eligible[0], 'receipt': eligible[1]},
            'requestIds': {step: str(uuid.uuid4()) for step in ('recall', 'cancel', 'receipt', 'rejectedRecall')},
            'before': before}
    migration.write_report(PLAN, plan)
    print(json.dumps({'passed': True, 'stage': 'postal-plan', 'selectedCards': 2,
                      'eligibleCards': len(eligible), 'businessWrites': 0}))


class Probe:
    def __init__(self, plan, attempt):
        self.plan, self.attempt = plan, attempt
        self.client = live.admin()
        self.scope = API + quote(plan['callsignId'], safe='')

    def path(self, role):
        return self.scope + '/cards/' + quote(self.plan['selected'][role], safe='')

    def call(self, step, method, path, body=None, expected=200):
        entry = {'step': step, 'method': method, 'path': path, 'body': body, 'state': 'SUBMITTING'}
        self.attempt['http'].append(entry)
        native.save(ATTEMPT, self.attempt)
        status, response = self.client.raw(method, path, body, timeout=30)
        entry.update(status=status, response=response, state='RECEIVED')
        native.save(ATTEMPT, self.attempt)
        require(status == expected, 'UNEXPECTED_HTTP_STATUS')
        return response

    def state(self, role, expected, required_action=None):
        path = self.path(role)
        status = self.call(role + '-status-' + expected, 'GET', path + '/status')
        require(status['cardId'] == self.plan['selected'][role] and not status['auditPending'], 'CARD_STATUS_NOT_READY')
        postal = status.get('postalDelivery')
        require(postal is not None and postal.get('dispatchedAt') is None, 'ORIGINAL_POSTAL_FACTS_CHANGED')
        active = [recall for recall in postal.get('recalls', []) if recall.get('cancellation') is None]
        actual = 'WAITING_RESEND' if active else ('RECEIVED' if postal.get('receipt') is not None else 'DISPATCHED')
        require(actual == expected, 'POSTAL_STATUS_MISMATCH')
        delivery = self.call(role + '-delivery-' + expected, 'GET', path + '/delivery')
        require(delivery.get('parcel') is None and delivery.get('history', []) == [], 'UNEXPECTED_PARCEL_HISTORY')
        listing = self.call(role + '-list-' + expected, 'GET', self.scope + '/cards?size=100&keyword='
                            + quote(status['cardId'], safe='') + '&delivery=' + expected)
        matches = [item for item in listing['items'] if item['cardId'] == status['cardId']]
        require(len(matches) == 1 and matches[0]['delivery'] == expected
                and matches[0]['version'] == status['version'], 'LIST_DETAIL_STATUS_MISMATCH')
        actions = self.call(role + '-actions-' + expected, 'GET', path + '/actions')
        require(actions['version'] == status['version'] and not actions['operationPending'], 'ACTIONS_NOT_READY')
        if required_action:
            require(required_action in actions['allowed'], 'REQUIRED_POSTAL_ACTION_MISSING')
        if expected == 'RECEIVED':
            require('RECALL_POSTAL_DELIVERY' not in actions['allowed'], 'CONFIRMED_RECALL_OFFERED')
        return status

    def command(self, step, role, endpoint, body):
        response = self.call(step, 'POST', self.path(role) + '/' + endpoint, body)
        repeated = self.call(step + '-repeat', 'POST', self.path(role) + '/' + endpoint, body)
        require(migration.equal(response, repeated), 'POSTAL_REPLAY_CHANGED_CARD_RESPONSE')
        require(not response['auditPending'], 'POSTAL_AUDIT_INCOMPLETE')
        current = self.call(step + '-repeat-status', 'GET', self.path(role) + '/status')
        require(current['version'] == response['version'] and not current['auditPending']
                and migration.equal(current['postalDelivery'], response['postalDelivery']), 'POSTAL_REPLAY_CHANGED_STORED_STATUS')
        # The full card content must stay frozen, including old unknown production details.
        baseline = self.attempt['cardViews'][role]
        fields = set(response) - {'version', 'postalDelivery', 'auditPending'}
        require(fields == set(baseline) - {'version', 'postalDelivery', 'auditPending'}
                and migration.equal({key: response[key] for key in fields},
                                    {key: baseline[key] for key in fields}), 'HTTP_CARD_CONTENT_CHANGED')
        return response


def unchanged(before, after, selected):
    require(before['haloContainerId'] == after['haloContainerId']
            and before['haloStartedAt'] == after['haloStartedAt'], 'HALO_PROCESS_CHANGED')
    for key in ('old', 'notices', 'archives', 'sourceStock'):
        require(migration.equal(before[key], after[key]), 'UNRELATED_SOURCE_OR_NOTIFICATION_CHANGED')
    old = {key: value for key, value in before['records'].items() if value['data']['kind'] != 'DailyAudit'}
    new = {key: value for key, value in after['records'].items() if value['data']['kind'] != 'DailyAudit'}
    require(old.keys() == new.keys(), 'BUSINESS_OBJECT_ADDED_OR_REMOVED')
    for key, entry in old.items():
        card = entry['data']
        if card['kind'] == 'Card' and card['metadata']['name'] in selected:
            current = new[key]['data']
            require(current.get('pendingAudit') is None
                    and migration.equal(frozen_card(card), frozen_card(current)), 'STORED_CARD_CONTENT_CHANGED')
        else:
            require(migration.equal(entry, new[key]), 'UNRELATED_BUSINESS_OBJECT_CHANGED')
    require(not any(entry['data']['kind'] == 'Parcel' for entry in new.values()), 'PARCEL_CREATED')


def run():
    require(PLAN.is_file() and not ATTEMPT.exists(), 'PLAN_REQUIRED_OR_ATTEMPT_ALREADY_EXISTS')
    plan = json.loads(PLAN.read_text(encoding='utf-8'))
    require(plan['runId'] == live.RUN, 'PLAN_RUN_MISMATCH')
    before, checked, report_sha = ready(plan['verificationLabel'])
    require(report_sha == plan['verificationSha256'] and checked['jobId'] == plan['jobId']
            and checked['targetDescriptor']['callsignId'] == plan['callsignId'], 'PLAN_VERIFICATION_CHANGED')
    require(len(set(plan['selected'].values())) == 2, 'DISTINCT_CARDS_REQUIRED')
    # Preparation fixes identities and versions; intervening business changes invalidate it.
    unchanged(plan['before'], before, set())
    attempt = {'runId': live.RUN, 'startedAt': native.stamp(), 'planSha256': native.digest(PLAN),
               'state': 'RUNNING', 'http': [], 'cardViews': {}, 'before': before}
    native.save(ATTEMPT, attempt, exclusive=True)
    try:
        probe = Probe(plan, attempt)
        overview = probe.call('migration-admission', 'GET', live.API)
        require(not overview['maintaining'] and any(job['id'] == plan['jobId'] and job['state'] == 'COMPLETED'
                for job in overview['jobs']), 'MIGRATION_NOT_RELEASED')
        for role in ('recall', 'receipt'):
            attempt['cardViews'][role] = probe.call(role + '-content-before', 'GET', probe.path(role))
        design_ids = sorted(entry['data']['metadata']['name'] for entry in before['records'].values()
                            if entry['data']['kind'] == 'CardDesign')
        stock_path = probe.scope + '/stock-summary?' + urlencode([('cardDesignId', name) for name in design_ids])
        stock = probe.call('stock-before', 'GET', stock_path)
        require(len(stock['items']) == len(design_ids) == 8
                and sorted(item['cardDesignId'] for item in stock['items']) == design_ids, 'INCOMPLETE_STOCK_SUMMARY')
        original = probe.state('recall', 'DISPATCHED', 'RECALL_POSTAL_DELIVERY')
        recipient = probe.state('receipt', 'DISPATCHED', 'CONFIRM_POSTAL_RECEIPT')
        ids = plan['requestIds']
        probe.command('recall', 'recall', 'postal-recall',
                      {'requestId': ids['recall'], 'version': original['version'], 'note': 'FUT-07 isolated verification'})
        recalled = probe.state('recall', 'WAITING_RESEND', 'CANCEL_POSTAL_RECALL')
        probe.command('cancel', 'recall', 'cancel-postal-recall',
                      {'requestId': ids['cancel'], 'version': recalled['version'], 'recallId': ids['recall'],
                       'reason': 'FUT-07 isolated verification before any repacking'})
        cancelled = probe.state('recall', 'DISPATCHED', 'RECALL_POSTAL_DELIVERY')
        require(len(cancelled['postalDelivery']['recalls']) == 1
                and cancelled['postalDelivery']['recalls'][0]['requestId'] == ids['recall']
                and cancelled['postalDelivery']['recalls'][0].get('cancellation') is not None, 'CANCELLED_RECALL_MISSING')
        probe.command('receipt', 'receipt', 'postal-receipt',
                      {'requestId': ids['receipt'], 'version': recipient['version']})
        confirmed = probe.state('receipt', 'RECEIVED')
        require(confirmed['postalDelivery'].get('recalls', []) == []
                and confirmed['postalDelivery']['receipt'].get('actor') == probe.client.user['name']
                and confirmed['postalDelivery']['receipt'].get('at') is not None, 'RECEIPT_FACTS_MISSING')
        probe.call('confirmed-recall-rejected', 'POST', probe.path('receipt') + '/postal-recall',
                   {'requestId': ids['rejectedRecall'], 'version': confirmed['version'], 'note': None}, expected=409)
        require(migration.equal(confirmed, probe.state('receipt', 'RECEIVED')), 'REJECTED_RECALL_CHANGED_CARD')
        require(migration.equal(stock, probe.call('stock-after', 'GET', stock_path)), 'INVENTORY_CHANGED')
        after = migration.snapshot()
        attempt['after'] = after
        unchanged(before, after, set(plan['selected'].values()))
        events = [event for entry in after['records'].values() if entry['data']['kind'] == 'DailyAudit'
                  for event in entry['data']['spec']['entries']]
        for step, role, action in [('recall', 'recall', 'RECALL_POSTAL_DELIVERY'),
                                   ('cancel', 'recall', 'CANCEL_POSTAL_RECALL'),
                                   ('receipt', 'receipt', 'CONFIRM_POSTAL_RECEIPT')]:
            matches = [event for event in events if event['id'] == plan['selected'][role] + ':postal:' + ids[step]]
            require(len(matches) == 1 and matches[0]['action'] == action, 'POSTAL_AUDIT_NOT_EXACTLY_ONCE')
        attempt.update(state='PASSED', finishedAt=native.stamp())
        native.save(ATTEMPT, attempt)
        print(json.dumps({'passed': True, 'stage': 'postal-live', 'selectedCards': 2, 'commands': 3,
                          'idempotentReplays': 3, 'rejectedConfirmedRecall': 409, 'postalAudits': 3,
                          'oldChanges': 0, 'inventoryChanges': 0, 'cardContentChanges': 0,
                          'parcelCount': 0, 'notificationChanges': 0}))
    except Exception as error:
        attempt.update(state='REQUIRES_INSPECTION', finishedAt=native.stamp(), errorType=type(error).__name__)
        native.save(ATTEMPT, attempt)
        raise


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=('prepare', 'run'))
    parser.add_argument('--verification-label', default='after-completion')
    args = parser.parse_args()
    try:
        prepare(args.verification_label) if args.action == 'prepare' else run()
    except Exception as error:
        code = str(error) if re.fullmatch('[A-Z_]+', str(error)) else type(error).__name__
        print(json.dumps({'passed': False, 'issue': code}))
        raise SystemExit(1) from None
