"""Recover only an original failed Card creation from this browser's own fixture.

Run after the root/validation READY message. Replays the exact recorded request,
proves stable Card identity/count/occupation and the original unique CREATE event.
It neither creates another request identity nor modifies deployment or old data.
"""

import argparse
from contextlib import redirect_stdout
from datetime import datetime, timezone
import hashlib
import io
import json
import re
import sys
from urllib.parse import urlencode
import uuid

from m0_smoke import API, BASE, ROOT, request
from m5_03_smoke import write_json


def main(run):
    assert re.fullmatch('[a-z0-9-]+', run)
    source = json.loads((ROOT / '.dev' / f'm6-01-browser-{run}.json').read_text(encoding='utf-8'))
    fixture = json.loads((ROOT / '.dev' / f'm6-01-browser-{run}-fixture.json').read_text(encoding='utf-8'))
    owner = json.loads((ROOT / '.dev/m2-03-fixture.json').read_text(encoding='utf-8'))['users']['owner']
    output = ROOT / 'docs/delivery/evidence' / f'm6-01-browser-recovery-{run}.json'
    private = ROOT / '.dev' / f'm6-01-browser-recovery-{run}.json'
    assert not output.exists() and not private.exists(), 'recovery evidence must not be overwritten'
    assert fixture['base'] == BASE == 'http://127.0.0.1:8091' and not fixture.get('browserComplete')
    failed = source['httpTrace'][-1]
    scope = fixture['scopes'][0]
    target = API + '/instances/' + scope
    assert failed['status'] == 503 and failed['method'] == 'POST' and failed['path'] == target + '/cards'
    command = failed['request']
    assert str(uuid.UUID(command['requestId'])) == command['requestId']
    assert command['batchId'] == fixture['batches'][0]['batchId'] and len(command['qsoIds']) == 1
    assert command['qsoIds'][0] in fixture['qsoOriginals']
    identity = scope + ':' + owner['name'] + ':' + command['requestId']
    card_id = 'card-' + str(uuid.UUID(bytes=hashlib.md5(identity.encode('utf-8')).digest(), version=3))
    checks, trace = [], []

    def check(value, label):
        checks.append({'check': label, 'passed': bool(value)})
        assert value, label
        print('PASS:', label, flush=True)

    def call(method, path, body=None, statuses=(200,)):
        assert method == 'GET' or method == 'POST' and path == failed['path'] and body == command
        with redirect_stdout(io.StringIO()):
            status, value = request(method, path, body, user=owner)
        trace.append({'method': method, 'path': path, 'request': body, 'status': status, 'response': value})
        write_json(private, {'trace': trace, 'checks': checks})
        assert status in statuses, 'unexpected recovery HTTP status ' + str(status)
        return value

    def audits(day):
        response = call('GET', target + '/audit?' + urlencode({'from': day, 'to': day, 'objectId': card_id, 'size': 100}))
        assert response['total'] <= 100 and all(row['objectId'] == card_id for row in response['items'])
        return response['items']

    report = {'run': run, 'at': datetime.now(timezone.utc).isoformat(), 'checks': checks}
    try:
        context = call('GET', API + '/card-instances/' + scope)
        check(context['callsign'] == 'BI1M601', 'recovery target is the exact new browser fixture instance')
        before = call('GET', target + '/cards/' + card_id + '/status')
        check(before['cardId'] == card_id and before['createdBy'] == owner['name'], 'original request deterministically identifies the original actor-owned Card')
        day = before['createdAt'][:10]
        original_events = audits(day)
        before_cards = call('GET', target + '/cards?size=100')
        before_stock = call('GET', target + '/cardbatches/' + command['batchId'])
        recovered = call('POST', failed['path'], command, (201,))
        after = call('GET', target + '/cards/' + card_id + '/status')
        after_cards = call('GET', target + '/cards?size=100')
        after_stock = call('GET', target + '/cardbatches/' + command['batchId'])
        events = audits(day)
        check(not after['auditPending'] and recovered['cardId'] == before['cardId'], 'exact original command recovers the saved Card without another identity')
        check(all(after[key] == before[key] for key in ('createdBy', 'createdAt', 'stage', 'batchId')),
              'original Card actor, business time, creation stage and batch remain unchanged')
        check(before_cards['total'] == after_cards['total'] and {row['cardId'] for row in before_cards['items']} == {row['cardId'] for row in after_cards['items']},
              'recovery creates zero additional Cards')
        check(before_stock == after_stock, 'recovery neither consumes another stock unit nor changes the independent batch')
        created = [row for row in events if row['action'] == 'CREATE']
        check(len(created) == 1 and created[0]['id'] == card_id + ':create'
              and created[0]['actor'] == before['createdBy'] and created[0]['occurredAt'] == before['createdAt'],
              'one original CREATE event retains its original event ID, actor and UTC business time')
        current = {row['id']: row for row in events}
        check(all(current.get(row['id']) == row for row in original_events), 'all audit events recorded before recovery remain identical')
    except Exception as error:
        report['failure'] = {'type': type(error).__name__}
        write_json(private, {'trace': trace, 'checks': checks, 'error': str(error)})
        print('FAIL:', type(error).__name__, flush=True)
    report.update(passed='failure' not in report, checkCount=len(checks), finishedAt=datetime.now(timezone.utc).isoformat())
    write_json(output, report)
    print('REPORT:', str(output.relative_to(ROOT)), flush=True)
    return 0 if report['passed'] else 1


if __name__ == '__main__':
    sys.stdout.reconfigure(encoding='utf-8')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--run', required=True)
    raise SystemExit(main(parser.parse_args().run))
