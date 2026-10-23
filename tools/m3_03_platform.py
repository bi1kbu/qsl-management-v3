"""Prepare and verify the M3-03 fill recovery fixture across a real Halo restart.

Run prepare-restart with the explicit halo-test artifact. Install the ordinary plugin
artifact and restart qsl-m0-halo before verify-restart. This script never restarts it.
"""
import argparse
from datetime import datetime, timezone
import json
import subprocess
import sys
import time
from urllib.parse import urlencode

from m0_smoke import API, BASE, ROOT, STATE, request
from m1_01_smoke import write_json

PROBE = '/apis/console.api.qslm3fillprobe.halo.run/v1alpha1'
RESTART = ROOT / '.dev/m3-03-platform-restart.json'
EVIDENCE = ROOT / 'docs/delivery/evidence/m3-03-platform-restart.json'
CHECKS = []


def main():
    sys.stdout.reconfigure(encoding='utf-8')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=('prepare-restart', 'verify-restart'))
    args = parser.parse_args()
    state = json.loads(STATE.read_text(encoding='utf-8'))
    source = json.loads((ROOT / '.dev/m2-03-fixture.json').read_text(encoding='utf-8'))
    assert state['base'] == source['base'] == BASE == 'http://127.0.0.1:8091'
    try:
        if args.mode == 'prepare-restart':
            prepare(state, source)
        else:
            verify(source)
    except Exception as error:
        write_json(ROOT / '.dev/m3-03-platform-error.json', {
            'mode': args.mode, 'failedAt': datetime.now(timezone.utc).isoformat(),
            'errorType': type(error).__name__, 'checks': CHECKS,
        })
        print('FAIL:', args.mode, type(error).__name__, '(private report saved in .dev)', flush=True)
        raise SystemExit(1) from None


def check(condition, label):
    CHECKS.append({'check': label, 'passed': bool(condition)})
    assert condition, label
    print('PASS:', label, flush=True)


def call(method, path, user, body=None, label='M3-03 restart HTTP'):
    status, payload = request(method, path, body, user=user)
    CHECKS.append({'check': label, 'passed': status == 200, 'status': status})
    assert status == 200, f'{label}: expected HTTP 200, got {status}'
    return payload


def prepare(state, source):
    owner_name = source['users']['owner']['name']
    status, report = request('POST', PROBE + '/prepare-restart?' + urlencode({'owner': owner_name}),
                             user=state['admin'])
    write_json(ROOT / '.dev/m3-03-platform-prepare-report.json', report)
    check(status == 200 and isinstance(report, dict) and report.get('passed') is True,
          'real Halo fill probe prepared isolated restart fixture')
    matches = [item for item in report['checks']
               if item.get('label') == 'native-owner-and-isolated-extension-fixture'
               and item.get('passed') is True]
    check(len(matches) == 1, 'probe returned one successful fixture check')
    evidence = matches[0]['evidence']
    required = ('callsignId', 'taskId', 'firstQsoId', 'secondQsoId',
                'expectedFirstQth', 'expectedSecondQth', 'expectedFirstVersion')
    check(all(evidence.get(key) for key in required), 'restart fixture has required IDs and expected facts')
    check(evidence['expectedPersistedState'] == 'RUNNING'
          and evidence['expectedFirstItemState'] == 'READY',
          'fixture retained a running task and unsaved first item result')
    fixture = {'base': BASE, 'preparedAt': report['finishedAt'],
               'jvmStart': report['jvmStart'],
               **{key: evidence[key] for key in required},
               'expectedPersistedState': evidence['expectedPersistedState'],
               'expectedFirstItemState': evidence['expectedFirstItemState']}
    write_json(RESTART, fixture)
    print('PASS: private fixture IDs stored in .dev; install ordinary jar and restart Halo before verify-restart',
          flush=True)


def verify(source):
    fixture = json.loads(RESTART.read_text(encoding='utf-8'))
    check(fixture['base'] == source['base'] == BASE, 'fixture belongs to this Halo endpoint')
    started = subprocess.run(['docker', 'inspect', '-f', '{{.State.StartedAt}}', 'qsl-m0-halo'],
                             capture_output=True, text=True, encoding='utf-8', check=True).stdout.strip()
    started_at = datetime.fromisoformat(started.replace('Z', '+00:00'))
    prepared_at = datetime.fromisoformat(fixture['preparedAt'].replace('Z', '+00:00'))
    check(started_at > prepared_at, 'Docker container started after fill fixture preparation')
    probe_status, _ = request('GET', PROBE + '/result', user=json.loads(STATE.read_text(encoding='utf-8'))['admin'])
    check(probe_status == 404, 'ordinary plugin artifact replaced the test-only probe')
    owner = source['users']['owner']
    instance = fixture['callsignId']
    task_id = fixture['taskId']
    base = API + '/instances/' + instance
    task_path = base + '/qso-fills/' + task_id
    task = call('GET', task_path, owner, label='read persisted fill task after restart')
    check(task['state'] == 'PAUSED' and '手动继续' in (task.get('reason') or '')
          and task['total'] == 2, 'old running task awaits manual continuation after actual restart')
    rows = call('GET', task_path + '/items?page=1&size=10', owner,
                label='read persisted fill items after restart')['items']
    by_id = {row['qsoId']: row for row in rows}
    first_id, second_id = fixture['firstQsoId'], fixture['secondQsoId']
    check(len(rows) == 2 and set(by_id) == {first_id, second_id},
          'exactly two fill items survived restart')
    check(by_id[first_id]['state'] == 'READY' and by_id[first_id]['attemptedAt']
          and by_id[second_id]['state'] == 'READY' and not by_id[second_id].get('attemptedAt'),
          'restart did not auto-run or mark the pending items')
    first = call('GET', base + '/qsos/' + first_id, owner,
                 label='read manually corrected first QSO before continuation')
    second = call('GET', base + '/qsos/' + second_id, owner,
                  label='read untouched second QSO before continuation')
    check(first['qth'] == fixture['expectedFirstQth']
          and first['version'] == fixture['expectedFirstVersion'] and second.get('qth') is None,
          'manual first-QSO correction and blank second QSO survived restart')
    first_sources = call('GET', base + '/qsos/' + first_id + '/sources', owner,
                         label='read first QSO source and retained values')
    check(len(first_sources['origins']) == 1 and len(first_sources['identities']) == 1
          and len(first_sources['retainedValues']) == 1,
          'source identity, raw origin, and effective retained value survived serialization')
    before_audit = audit_events(owner, instance, first_id, first['createdAt'], fixture['preparedAt'])
    check(count_action(before_audit, 'FILL_EMPTY') == 1,
          'first QSO has exactly one fill audit before retry')
    qso_list = call('GET', base + '/qsos?page=1&size=100', owner,
                    label='count isolated QSO records before continuation')
    check(qso_list['total'] == 2, 'fixture has exactly two QSO records')

    original_runner = task['runner']
    first_attempted_at = by_id[first_id]['attemptedAt']
    administrator = json.loads(STATE.read_text(encoding='utf-8'))['admin']
    call('POST', task_path + '/continue', administrator, {'version': task['version']},
         label='authorized administrator triggers continuation without taking over original runner')
    deadline = time.monotonic() + 60
    while time.monotonic() < deadline:
        task = call('GET', task_path, owner, label='poll resumed fill task')
        if task['state'] == 'COMPLETED':
            break
        assert task['state'] != 'PAUSED', 'manual continuation paused unexpectedly'
        time.sleep(1)
    check(task['state'] == 'COMPLETED', 'manually resumed fill task completed')
    check(task['runner'] == original_runner == owner['name'],
          'another authorized caller did not replace the original task runner')
    rows = call('GET', task_path + '/items?page=1&size=10', owner,
                label='read final fill item outcomes')['items']
    by_id = {row['qsoId']: row for row in rows}
    check(all(by_id[qso_id]['state'] == 'APPLIED' and 'qth' in by_id[qso_id]['changedFields']
              for qso_id in (first_id, second_id)),
          'receipt recovery and second live fill both saved APPLIED qth outcomes')
    check(all(by_id[qso_id]['actor'] == original_runner for qso_id in (first_id, second_id))
          and by_id[first_id]['attemptedAt'] == first_attempted_at,
          'new write retains original runner and committed item retains original actor and time')
    first_after = call('GET', base + '/qsos/' + first_id, owner,
                       label='read first QSO after receipt recovery')
    second_after = call('GET', base + '/qsos/' + second_id, owner,
                        label='read second QSO after live fill')
    check(first_after['qth'] == fixture['expectedFirstQth']
          and first_after['version'] == fixture['expectedFirstVersion']
          and second_after['qth'] == fixture['expectedSecondQth'],
          'receipt recovery preserved later manual edit while second QSO was filled')
    check(call('GET', base + '/qsos?page=1&size=100', owner,
               label='count isolated QSO records after continuation')['total'] == 2,
          'continuation did not duplicate QSO records')
    after_sources = call('GET', base + '/qsos/' + first_id + '/sources', owner,
                         label='read unchanged provenance after continuation')
    check(after_sources == first_sources, 'fill recovery did not rewrite raw sources or retained values')
    first_audit = audit_events(owner, instance, first_id, first['createdAt'], fixture['preparedAt'])
    second_audit = audit_events(owner, instance, second_id, second['createdAt'],
                                datetime.now(timezone.utc).isoformat())
    check(count_action(first_audit, 'FILL_EMPTY') == 1
          and count_action(second_audit, 'FILL_EMPTY') == 1,
          'fill audit recorded once per changed QSO without duplicate recovery audit')
    check(count_action(first_audit, 'CREATE_IMPORT') == 1
          and count_action(second_audit, 'CREATE_IMPORT') == 1,
          'source creation audit remained unique')
    public = {'origin': BASE, 'recordedAt': datetime.now(timezone.utc).isoformat(),
              'containerStartedAt': started, 'actualJvmRestartVerified': True,
              'passed': True, 'checks': CHECKS}
    write_json(EVIDENCE, public)
    print('PASS: real restart and manual fill recovery verified; public evidence has no credentials or IDs',
          flush=True)


def audit_events(owner, instance, qso_id, created_at, relevant_at):
    days = {created_at[:10], relevant_at[:10], datetime.now(timezone.utc).date().isoformat()}
    found = {}
    for day in sorted(days):
        query = urlencode({'date': day, 'objectId': qso_id, 'page': 1, 'size': 100})
        rows = call('GET', API + '/instances/' + instance + '/audit?' + query, owner,
                    label='read QSO audit on ' + day)['items']
        for row in rows:
            found[row['id']] = row
    return list(found.values())


def count_action(events, action):
    return sum(event['action'] == action for event in events)


if __name__ == '__main__':
    main()
