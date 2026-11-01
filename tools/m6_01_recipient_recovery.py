"""Recover only the saved first-QSO audit from recipient-verified, without recreation.

The failed fixture and original request trace stay immutable. Full responses are
private; published evidence contains assertion labels and counts only.
"""

from contextlib import redirect_stdout
from datetime import datetime, timezone
import hashlib
import io
import json
import sys
from urllib.parse import urlencode

from m0_smoke import API, BASE, ROOT, STATE, request
from m5_03_smoke import write_json


def main():
    sys.stdout.reconfigure(encoding='utf-8')
    checks, trace = [], []
    fixture_path = ROOT / '.dev/m6-01-recipient-verified-fixture.json'
    original_bytes = fixture_path.read_bytes()
    fixture = json.loads(original_bytes)
    owner = json.loads((ROOT / '.dev/m2-03-fixture.json').read_text(encoding='utf-8'))['users']['owner']
    state = json.loads(STATE.read_text(encoding='utf-8'))
    stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')

    def check(value, label):
        checks.append({'check': label, 'passed': bool(value)})
        assert value, label
        print('PASS:', label, flush=True)

    def call(method, target, label):
        assert target.startswith(prefix + '/')
        assert method == 'GET' or method == 'POST' and target == prefix + '/qsos/' + qso_id + '/retry-audit'
        with redirect_stdout(io.StringIO()):
            status, value = request(method, target, user=owner)
        trace.append({'method': method, 'path': target, 'status': status, 'response': value})
        check(status == 200, label)
        return value

    passed, error_type = False, None
    try:
        check(fixture['base'] == state['base'] == BASE == 'http://127.0.0.1:8091'
              and not fixture['complete'] and len(fixture['scopes']) == 1
              and fixture['instances'][0]['callsign'] == 'BI1M601',
              'recovery is restricted to the original failed isolated recipient fixture')
        prefix = API + '/instances/' + fixture['scopes'][0]
        sources = list((ROOT / '.dev').glob('m6-01-recipient-verified-smoke-*.json'))
        check(len(sources) == 1, 'one immutable original failed request trace exists')
        source_bytes = sources[0].read_bytes()
        failed = [row for row in json.loads(source_bytes)['trace']
                  if row['method'] == 'POST' and row['path'] == prefix + '/qsos' and row['status'] == 503]
        check(len(failed) == 1, 'the original QSO create failed only at its saved audit boundary')
        command = failed[0]['request']
        listed = call('GET', prefix + '/qsos?page=1&size=100', 'read only the failed fixture QSO collection')
        check(listed['total'] == 1 and len(listed['items']) == 1, 'exactly one original source exists before recovery')
        qso_id = listed['items'][0]['qsoId']
        before = call('GET', prefix + '/qsos/' + qso_id, 'read the persisted original source before audit recovery')
        check(before['auditPending'] and before['callsignId'] == fixture['scopes'][0],
              'the saved source has its original audit pending in the correct instance')
        check(all(before[key] == value for key, value in command.items()
                  if key != 'requestId' and value is not None)
              and before['callSubject'] == 'JA1M611'
              and before['createdBy'] == before['updatedBy'] == owner['name']
              and before['createdAt'] == before['updatedAt'],
              'saved source retains the original command facts, resolved main, original person and creation time')
        after = call('POST', prefix + '/qsos/' + qso_id + '/retry-audit', 'acknowledge the saved original audit event without a create request')
        stable = lambda value: {key: item for key, item in value.items() if key not in ('version', 'auditPending')}
        check(stable(before) == stable(after) and not after['auditPending'] and after['version'] > before['version'],
              'audit acknowledgement changes only the acknowledgement flag and object version')
        replay = call('POST', prefix + '/qsos/' + qso_id + '/retry-audit', 'repeat original audit recovery safely')
        check(replay == after, 'already acknowledged recovery is a stable read with no new object version')
        query = urlencode({'from': before['createdAt'][:10], 'to': datetime.now(timezone.utc).date().isoformat(),
                           'objectId': qso_id, 'page': 1, 'size': 100})
        audit = call('GET', prefix + '/audit?' + query, 'read the source original event after recovery')
        check(audit['total'] == 1 and len(audit['items']) == 1, 'exactly one original source audit event exists after repeated recovery')
        event = audit['items'][0]
        check(event['id'] == qso_id + ':create' and event['action'] == 'CREATE'
              and event['objectId'] == qso_id and event['resource'] == 'Qso'
              and event['callsignId'] == before['callsignId'] and event['actor'] == before['createdBy']
              and event['occurredAt'] == before['createdAt'],
              'recovered event retains its original identity, scope, action, person and UTC instant')
        changes = {row['field']: row for row in event['changes']}
        expected = {key: value for key, value in command.items() if key != 'requestId' and value is not None}
        expected.update(callSubject=before['callSubject'], activityName=before['activityName'])
        check(len(changes) == len(event['changes']) and changes == {
            key: {'field': key, 'before': None, 'after': value} for key, value in expected.items()},
            'recovered creation changes exactly preserve every original field and activity fact')
        final = call('GET', prefix + '/qsos?page=1&size=100', 'read source collection after both audit acknowledgements')
        check(final['total'] == 1 and final['items'] == [after], 'audit recovery never duplicates the original QSO source')
        check(fixture_path.read_bytes() == original_bytes and sources[0].read_bytes() == source_bytes,
              'failed fixture and original 503 request evidence remain byte-for-byte unchanged')
        passed = True
    except Exception as error:
        error_type = type(error).__name__
        checks.append({'check': 'targeted saved-source recovery completed', 'passed': False, 'errorType': error_type})
        print('FAIL:', error_type, str(error), flush=True)
    write_json(ROOT / '.dev' / ('m6-01-recipient-audit-recovery-' + stamp + '.json'),
               {'passed': passed, 'fixtureSha256': hashlib.sha256(original_bytes).hexdigest(), 'trace': trace})
    write_json(ROOT / 'docs/delivery/evidence' / ('m6-01-recipient-audit-recovery-' + stamp + '.json'),
               {'passed': passed, 'checkCount': len(checks), 'passedCheckCount': sum(row['passed'] for row in checks),
                'checks': checks, 'errorType': error_type})
    raise SystemExit(0 if passed else 1)


if __name__ == '__main__':
    main()
