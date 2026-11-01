"""Real batch-result and important-read checks, with frozen results for cleanup/restart readback."""
import argparse
from contextlib import redirect_stdout
from datetime import datetime, timezone
import io
import json
import time
import uuid
from m0_smoke import API, BASE, ROOT, request
from m5_03_smoke import write_json


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--readback', action='store_true')
    args = parser.parse_args()
    source = ROOT / '.dev/m6-04-tasks.json'
    owner = json.loads((ROOT / '.dev/m2-03-fixture.json').read_text(encoding='utf-8'))['users']['owner']
    checks = []
    saved = json.loads(source.read_text(encoding='utf-8')) if args.readback else {}

    def check(value, name):
        checks.append({'check': name, 'passed': bool(value)})
        assert value, name

    def call(method, path, body=None):
        with redirect_stdout(io.StringIO()):
            status, value = request(method, path, body, user=owner)
        check(status in (200, 201), method + ' ' + path)
        return value

    def create(path, **fields):
        return call('POST', path, {'requestId': str(uuid.uuid4()), **fields})

    def wait(path):
        for _ in range(100):
            value = call('GET', path)
            if value['state'] == 'COMPLETED' and not value['auditPending']:
                return value
            assert value['state'] not in ('PAUSED', 'FAILED'), value.get('reason')
            time.sleep(0.1)
        raise AssertionError('task did not complete')

    passed = False
    try:
        if args.readback:
            for path, previous in saved['frozen'].items():
                check(call('GET', path) == previous, 'task results and business modifier metadata retained after cleanup/restart')
        else:
            assert not source.exists(), 'use readback rather than creating duplicate fixtures'
            instance = create(API + '/instances', callsign='BI1M604')
            scope = API + '/instances/' + instance['callsignId']
            saved = {'base': BASE, 'callsignId': instance['callsignId'], 'frozen': {}}
            qsos = [create(scope + '/qsos', activityId=instance['defaultActivity']['activityId'],
                qsoDate='2026-11-01', timeOn=f'01:0{number}', stationCallsign='BI1M604', call=f'BG4M604{number}',
                mode='SSB', band='20m', myCity='北京', qth='上海') for number in (1, 2)]
            design = create(scope + '/carddesigns', name='M604任务验证', purpose='QSL', qsoCapacity=1, enabled=True)
            batch = create(scope + '/cardbatches', cardDesignId=design['cardDesignId'], name='M604任务批次', totalQuantity=5, initialAvailable=5)
            task = create(scope + '/card-builds', batchId=batch['batchId'], scope='SELECTED',
                          qsoIds=[qso['qsoId'] for qso in qsos], filters=None)
            task_path = scope + '/card-builds/' + task['id']
            check(task['totalCards'] == 2, 'two planned cards before concurrent occupancy')
            create(scope + '/cards', batchId=batch['batchId'], qsoIds=[qsos[1]['qsoId']])
            task = call('POST', task_path + '/confirm', {'version': task['version'],
                'designVersion': design['version'], 'batchVersion': batch['version']})
            if task['state'] == 'PAUSED':
                check(task['currentStock'] is not None, 'changed stock exposes actual current snapshot')
                task = call('POST', task_path + '/continue', {'version': task['version'],
                    'designVersion': task['currentStock']['design']['version'],
                    'batchVersion': task['currentStock']['batch']['version']})
            task = wait(task_path)
            check(task['counts'].get('CREATED') == 1 and task['counts'].get('SKIPPED') == 1,
                  'actual result is one created and one skipped, not two planned successes')
            items = call('GET', task_path + '/items?page=1&size=20')
            check(sorted(item['state'] for item in items['items']) == ['CREATED', 'SKIPPED'], 'per-card receipts match summary')
            check(call('GET', scope + '/cardbatches/' + batch['batchId'])['available'] == 3, 'only the two actual cards occupy inventory')
            audit_path = scope + '/audit?from=0000-01-01&to=9999-12-31&resource=CardBuildTask&objectId=' + task['id']
            count = call('GET', audit_path)['total']
            call('GET', scope + '/card-builds?page=1&size=20')
            check(call('GET', audit_path)['total'] == count, 'ordinary task list does not append read audit')
            again = call('GET', task_path)
            check(again == task, 'important read does not mutate task content, version or modification metadata')
            check(call('GET', audit_path)['total'] == count + 1, 'task detail still appends exactly one important-read audit')
            fill = create(scope + '/qso-fills', scope={'kind': 'SELECTED', 'qsoIds': [qso['qsoId'] for qso in qsos],
                          'activityId': None, 'batchId': None}, fields={'gridsquare': 'PM01'},
                          evidence='M604 明确的测试资料', confirmFrequencyConflict=False)
            fill_path = scope + '/qso-fills/' + fill['id']
            call('POST', fill_path + '/confirm', {'version': fill['version']})
            fill = wait(fill_path)
            check(fill['counts'].get('APPLIED') == 2, 'bulk fill reports actual applied records')
            for path in (task_path, task_path + '/items?page=1&size=20', fill_path, fill_path + '/items?page=1&size=20'):
                saved['frozen'][path] = call('GET', path)
            saved['complete'] = True
            write_json(source, saved)
        passed = True
    finally:
        stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
        write_json(ROOT / 'docs/delivery/evidence' / f'm6-04-tasks-{"readback" if args.readback else "run"}-{stamp}.json',
                   {'passed': passed, 'checkCount': len(checks), 'checks': checks})
        print('M604 tasks', 'PASS' if passed else 'FAIL', len(checks), flush=True)


if __name__ == '__main__':
    main()
