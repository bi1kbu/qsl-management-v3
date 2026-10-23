"""Run the isolated M3-02 real Extension fault-injection probe on Halo 8091."""
import argparse
from datetime import datetime, timezone
import json
import subprocess
import sys
import time
from urllib.parse import urlencode

from m0_smoke import API, BASE, ROOT, STATE, request
from m1_01_smoke import write_json

PROBE = '/apis/console.api.qslm3importprobe.halo.run/v1alpha1'
RESTART = ROOT / '.dev/m3-02-platform-restart.json'
RESTART_AFTER = ROOT / '.dev/m3-02-platform-restart-verified.json'
CHECKS = []


def main():
    sys.stdout.reconfigure(encoding='utf-8')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=('run', 'result', 'prepare-restart', 'verify-restart'))
    args = parser.parse_args()
    state = json.loads(STATE.read_text(encoding='utf-8'))
    source = json.loads((ROOT / '.dev/m2-03-fixture.json').read_text(encoding='utf-8'))
    assert state['base'] == source['base'] == BASE == 'http://127.0.0.1:8091'
    try:
        if args.mode in ('run', 'result'):
            run_or_result(args.mode, state, source)
        elif args.mode == 'prepare-restart':
            prepare_restart(state, source)
        else:
            verify_restart(state, source)
    except Exception as error:
        write_json(ROOT / '.dev/m3-02-platform-error.json', {
            'mode': args.mode, 'failedAt': datetime.now(timezone.utc).isoformat(),
            'errorType': type(error).__name__, 'checks': CHECKS,
        })
        print('FAIL:', args.mode, type(error).__name__, '(private evidence saved in .dev)', flush=True)
        raise SystemExit(1) from None


def check(condition, label):
    CHECKS.append({'check': label, 'passed': bool(condition)})
    assert condition, label
    print('PASS:', label, flush=True)


def call(method, path, user, body=None, expected=200, label='M3-02 restart HTTP'):
    status, payload = request(method, path, body, user=user)
    CHECKS.append({'check': label, 'passed': status == expected, 'status': status})
    assert status == expected, f'{label}: expected HTTP {expected}, got {status}'
    return payload


def run_or_result(mode, state, source):
    path = PROBE + '/result'
    if mode == 'run':
        path = PROBE + '/verify?' + urlencode({n: source['users'][n]['name'] for n in ('owner', 'operator')})
    status, report = request('POST' if mode == 'run' else 'GET', path, user=state['admin'])
    if status != 200:
        status, report = request('GET', PROBE + '/result', user=state['admin'])
    write_json(ROOT / '.dev/m3-02-platform.json', report)
    assert status == 200 and isinstance(report, dict), \
        'probe unavailable; details kept in .dev, no rerun performed'
    public = {'origin': BASE, 'recordedAt': datetime.now(timezone.utc).isoformat(),
              'passed': report.get('passed', False), 'actualJvmRestartVerified': False,
              'checks': report.get('checks', [])}
    write_json(ROOT / 'docs/delivery/evidence/m3-02-platform.json', public)
    for item in public['checks']:
        print('PASS:' if item.get('passed') else 'FAIL:', item.get('label'))
    assert public['passed'], 'M3-02 real Halo probe reported a failure'


def prepare_restart(state, source):
    query = urlencode({n: source['users'][n]['name'] for n in ('owner', 'operator')})
    status, report = request('POST', PROBE + '/prepare-restart?' + query, user=state['admin'])
    write_json(ROOT / '.dev/m3-02-platform-prepare-restart-report.json', report)
    assert status == 200 and isinstance(report, dict) and report.get('passed') is True, \
        'restart fixture probe failed; no retry performed'
    matches = [item for item in report.get('checks', [])
               if item.get('label') == 'prepare-real-restart-with-committed-qso-and-pending-entry'
               and item.get('passed') is True]
    assert len(matches) == 1, 'restart fixture report is incomplete'
    evidence = matches[0].get('evidence', {})
    required = ('callsignId', 'batchId', 'qsoId', 'expectedQsoVersion', 'expectedQsoQth',
                'expectedPersistedState', 'expectedEntryState')
    assert all(evidence.get(name) for name in required), 'restart fixture evidence is incomplete'
    assert evidence['expectedPersistedState'] == 'RUNNING' and evidence['expectedEntryState'] == 'READY'
    fixture = {'base': BASE, 'preparedAt': report['finishedAt'], 'jvmStart': report['jvmStart'],
               'callsignId': evidence['callsignId'], 'batchId': evidence['batchId'],
               'qsoId': evidence['qsoId'], 'expectedQsoVersion': evidence['expectedQsoVersion'],
               'expectedQsoQth': evidence['expectedQsoQth'],
               'expectedPersistedState': evidence['expectedPersistedState'],
               'expectedEntryState': evidence['expectedEntryState']}
    write_json(RESTART, fixture)
    CHECKS.append({'check': 'prepared-private-fixture-for-actual-docker-restart', 'passed': True})
    public = {'origin': BASE, 'recordedAt': datetime.now(timezone.utc).isoformat(),
              'passed': True, 'actualJvmRestartVerified': False,
              'checks': [{'label': 'native-local-upload-and-qso-commit-before-result-failure', 'passed': True},
                         {'label': 'persisted-running-batch-ready-entry-and-manual-edit', 'passed': True}]}
    write_json(ROOT / 'docs/delivery/evidence/m3-02-platform-restart-prepare.json', public)
    print('PASS: prepared isolated M3-02 restart fixture; private IDs are stored in .dev', flush=True)


def verify_restart(state, source):
    fixture = json.loads(RESTART.read_text(encoding='utf-8'))
    assert fixture['base'] == source['base'] == BASE
    started = subprocess.run(['docker', 'inspect', '-f', '{{.State.StartedAt}}', 'qsl-m0-halo'],
                             capture_output=True, text=True, encoding='utf-8', check=True).stdout.strip()
    started_at = datetime.fromisoformat(started.replace('Z', '+00:00'))
    prepared_at = datetime.fromisoformat(fixture['preparedAt'].replace('Z', '+00:00'))
    check(started_at > prepared_at, 'Docker container started after restart fixture was prepared')
    owner = source['users']['owner']
    instance_id, batch_id, qso_id = fixture['callsignId'], fixture['batchId'], fixture['qsoId']
    base = API + '/instances/' + instance_id
    imports = base + '/imports/' + batch_id
    batch = call('GET', imports, owner, label='read persisted restart batch')
    check(batch['state'] == 'PAUSED' and '手动继续' in (batch.get('reason') or ''),
          'batch remains manually resumable after real restart')
    check(batch['prepared'] is True and batch['total'] == 1,
          'prepared batch facts survived real restart')
    listing = call('GET', imports + '/entries?page=1&size=10', owner,
                   label='read persisted restart entry')['items']
    check(len(listing) == 1 and listing[0]['state'] == 'READY' and listing[0].get('attemptedAt'),
          'restart did not auto-run the pending row')
    check(listing[0].get('qsoId') in (None, ''), 'pending entry has no saved result QSO ID')
    qso_path = base + '/qsos/' + qso_id
    qso = call('GET', qso_path, owner, label='read QSO committed before restart')
    check(qso['qsoId'] == qso_id and qso['version'] == fixture['expectedQsoVersion']
          and qso['qth'] == fixture['expectedQsoQth'],
          'real restart preserved the manual QSO edit without rerunning the row')
    check(qso['importOrigin']['batchId'] == batch_id and qso['importOrigin']['recordNumber'] == 1,
          'QSO import provenance survived real restart')
    qso_list = call('GET', base + '/qsos?page=1&size=100', owner,
                    label='count QSO records before manual continuation')
    check(qso_list['total'] == 1 and [item['qsoId'] for item in qso_list['items']] == [qso_id],
          'exactly one QSO exists before manual continuation')
    audit_events = import_audit(owner, instance_id, qso)
    check(len([event for event in audit_events if event['action'] == 'CREATE_IMPORT']) == 1,
          'exactly one source-hash audit event exists before continuation')

    call('POST', imports + '/continue', owner, {'version': batch['version']},
         label='manually continue batch after real restart')
    deadline = time.monotonic() + 60
    while time.monotonic() < deadline:
        batch = call('GET', imports, owner, label='poll manually continued batch')
        if batch['state'] == 'COMPLETED':
            break
        assert batch['state'] not in ('PAUSED', 'DRAFT'), 'manual continuation paused unexpectedly'
        time.sleep(1)
    check(batch['state'] == 'COMPLETED', 'manually continued batch completed')
    rows = call('GET', imports + '/entries?page=1&size=10', owner,
                label='read result after manual continuation')['items']
    check(len(rows) == 1 and rows[0]['state'] == 'IMPORTED' and rows[0]['qsoId'] == qso_id,
          'manual continuation saved exactly one result for the existing QSO')
    completed_qso = call('GET', qso_path, owner, label='verify QSO after manual continuation')
    check(completed_qso['version'] == fixture['expectedQsoVersion']
          and completed_qso['qth'] == fixture['expectedQsoQth']
          and completed_qso['importOrigin'] == qso['importOrigin'],
          'manual continuation preserved QSO version, edit, and source provenance')
    completed_list = call('GET', base + '/qsos?page=1&size=100', owner,
                          label='count QSO records after manual continuation')
    check(completed_list['total'] == 1 and [item['qsoId'] for item in completed_list['items']] == [qso_id],
          'manual continuation did not duplicate the QSO')
    after_audit = import_audit(owner, instance_id, completed_qso)
    check(len([event for event in after_audit if event['action'] == 'CREATE_IMPORT']) == 1,
          'manual continuation did not duplicate source-hash audit')
    public = {'origin': BASE, 'recordedAt': datetime.now(timezone.utc).isoformat(),
              'containerStartedAt': started, 'actualJvmRestartVerified': started_at > prepared_at,
              'passed': True, 'checks': CHECKS}
    write_json(RESTART_AFTER, {'base': BASE, 'verifiedAt': public['recordedAt'],
                               'containerStartedAt': started, 'passed': True, 'checks': CHECKS})
    sanitized = {'origin': BASE, 'recordedAt': public['recordedAt'],
                 'containerStartedAt': started, 'actualJvmRestartVerified': True,
                 'passed': True, 'checks': CHECKS}
    write_json(ROOT / 'docs/delivery/evidence/m3-02-platform-restart.json', sanitized)
    print('PASS: real Docker restart retained M3-02 state; manual continuation completed without duplicate QSO',
          flush=True)


def import_audit(owner, instance_id, qso):
    day = qso['createdAt'][:10]
    path = API + '/instances/' + instance_id + '/audit?' + urlencode({
        'date': day, 'objectId': qso['qsoId'], 'page': 1, 'size': 100,
    })
    events = call('GET', path, owner, label='read import QSO audit events')['items']
    origin_hash = qso['importOrigin']['fileSha256']
    matches = [event for event in events if event['action'] == 'CREATE_IMPORT']
    assert len(matches) == 1
    assert any(change['field'] == 'importFileSha256' and change.get('after') == origin_hash
               for change in matches[0]['changes'])
    return events


if __name__ == '__main__':
    main()
