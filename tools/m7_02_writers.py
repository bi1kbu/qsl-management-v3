"""Five real operators write separate QSOs; first responses are never retried."""

from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import secrets
import threading
import time
import uuid

from m7_02_env import API, CONSOLE, CREDENTIALS, PRIVATE, ROOT, Client, read, target, write
from m7_02_measure import Resources, dataset, percentile
from m3_02_smoke import multipart

PER_WRITER = 20


def prepare(main=False):
    fixture_path = PRIVATE / ('writers-main.json' if main else 'writers.json')
    environment, _ = target()
    credentials = read(CREDENTIALS)
    admin, owner = Client(credentials['admin']), Client(credentials['owner'])
    if not fixture_path.exists():
        write(fixture_path, {'runId': environment['runId'], 'requestId': str(uuid.uuid4()), 'grants': {}})
    fixture = read(fixture_path)
    assert fixture['runId'] == environment['runId']
    if 'instance' not in fixture:
        fixture['instance'] = (read(PRIVATE / 'fixture.json')['main'] if main else owner.call('POST', API + '/instances',
            {'requestId': fixture['requestId'], 'callsign': 'BI1M702W'}, expected=(201,)))
        write(fixture_path, fixture)
    path = API + '/instances/' + fixture['instance']['callsignId']
    for number in range(5):
        label = f'writer{number}'
        if label not in credentials:
            credentials[label] = {'name': 'm702-' + label, 'password': 'M702!' + secrets.token_hex(20)}
            write(CREDENTIALS, credentials)
        user = credentials[label]
        status = admin.raw('GET', '/api/v1alpha1/users/' + user['name'])[0]
        if status == 404:
            admin.call('POST', CONSOLE + '/users', {**user, 'displayName': user['name'],
                'email': user['name'] + '@example.invalid', 'roles': ['qsl-management-operator']}, expected=(200, 201))
        else:
            assert status == 200
        if label not in fixture['grants']:
            fixture['grants'][label] = owner.call('POST', path + '/grants',
                {'requestId': str(uuid.uuid4()), 'username': user['name'],
                 'p01': 'READ', 'p02': 'OPERATE', 'p03': 'READ'}, expected=(201,))
            write(fixture_path, fixture)
        Client(user)
    print('PASS five distinct native operators prepared outside measured interval', flush=True)


def run(mixed, main=False):
    fixture_path = PRIVATE / ('writers-main.json' if main else 'writers.json')
    station = 'BI1M702' if main else 'BI1M702W'
    environment, _ = target()
    fixture, credentials = read(fixture_path), read(CREDENTIALS)
    assert fixture['runId'] == environment['runId']
    owner = Client(credentials['owner'])
    clients = [Client(credentials[f'writer{number}']) for number in range(5)]
    path = API + '/instances/' + fixture['instance']['callsignId']
    before = owner.call('GET', path + '/qsos?size=1')['total']
    assert before == (10000 if main else 0) + (100 if mixed else 0), 'do not rerun a partially written scenario as a clean measurement'
    stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')
    label = ('mixed' if mixed else 'writers') + ('-main' if main else '')
    report = {'runId': environment['runId'], 'scenario': label, 'writers': 5,
              'writesPerPerson': PER_WRITER, 'thinkSeconds': 0, 'previous': before,
              'backgroundImportRows': 100 if mixed else 0, 'mainInstance': main, 'passed': False}
    output = ROOT / 'docs/delivery/evidence' / f'm7-02-{label}-{stamp}.json'
    private = PRIVATE / f'{label}-{stamp}'
    private.mkdir(exist_ok=False)
    requests = [[str(uuid.uuid4()) for _ in range(PER_WRITER)] for _ in range(5)]
    write(private / 'requests.json', requests)
    sampler = Resources(environment['container'])
    sampler.start()
    barrier = threading.Barrier(5)
    responses = []
    import_progress = []
    begin = time.monotonic()

    def worker(number):
        client = clients[number]
        results = []
        barrier.wait(timeout=30)
        for index, request_id in enumerate(requests[number]):
            row = {'requestId': request_id, 'activityId': fixture['instance']['defaultActivity']['activityId'],
                   'qsoDate': '2026-02-02' if mixed else '2026-02-01', 'timeOn': f'12:{index:02}:00',
                   'stationCallsign': station, 'call': f'BG4W{number}{index:02}',
                   'mode': 'SSB', 'band': '20m', 'myCity': 'Write Site A', 'qth': 'Write Site B'}
            started = time.monotonic()
            try:
                status, value, duration, _ = client.raw('POST', path + '/qsos', row)
                results.append({'writer': number, 'index': index, 'startSeconds': started - begin,
                                'endSeconds': time.monotonic() - begin, 'seconds': duration, 'status': status,
                                'qsoId': value.get('qsoId') if isinstance(value, dict) else None,
                                'response': value})
            except Exception as error:
                results.append({'writer': number, 'index': index, 'startSeconds': started - begin,
                                'endSeconds': time.monotonic() - begin, 'seconds': time.monotonic() - started,
                                'status': 0, 'errorType': type(error).__name__})
        write(private / f'writer-{number}.json', results)
        return results

    try:
        batch = None
        if mixed:
            raw = dataset(10001, 10100, station=station)
            (private / 'mixed.adi').write_bytes(raw)
            body, media = multipart(raw, 'm702-mixed.adi', 'ADI')
            batch = owner.call('POST', path + '/imports', body, media=media, expected=(200, 201))
            preview = owner.call('GET', path + '/imports/' + batch['id'] + '/preview?format=ADI&page=1&size=20')
            assert preview['invalid'] == 0 and not preview['issues']
            owner.call('POST', path + '/imports/' + batch['id'] + '/confirm',
                {'version': batch['version'], 'format': 'ADI', 'activityId': None,
                 'sourceLabel': 'M7-02 concurrent writes', 'acknowledgeMissingIdentity': True})
            deadline = time.monotonic() + 600
            while time.monotonic() < deadline:
                batch = owner.call('GET', path + '/imports/' + batch['id'])
                if batch['state'] == 'RUNNING':
                    break
                assert batch['state'] == 'PREPARING', 'import not running for concurrent-write measurement'
                time.sleep(1)
            assert batch['state'] == 'RUNNING'
            report['batchId'] = batch['id']
        begin = time.monotonic()
        with ThreadPoolExecutor(max_workers=5) as pool:
            futures = [pool.submit(worker, number) for number in range(5)]
            while not all(future.done() for future in futures):
                if mixed:
                    batch = owner.call('GET', path + '/imports/' + batch['id'])
                    import_progress.append({'seconds': time.monotonic() - begin,
                                            'state': batch['state'], 'counts': batch['counts']})
                time.sleep(5)
            for future in futures:
                responses.extend(future.result())
        report['writerWallSeconds'] = max(row['endSeconds'] for row in responses)
        report['submissionLatency'] = percentile([row['seconds'] for row in responses])
        report['successfulResponses'] = sum(row['status'] == 201 for row in responses)
        report['failedResponses'] = len(responses) - report['successfulResponses']
        report['perWriter'] = [{**percentile([row['seconds'] for row in responses if row['writer'] == number]),
            'writer': number, 'success': sum(row['writer'] == number and row['status'] == 201 for row in responses)}
            for number in range(5)]
        if mixed:
            deadline = time.monotonic() + 1800
            while time.monotonic() < deadline:
                batch = owner.call('GET', path + '/imports/' + batch['id'])
                import_progress.append({'seconds': time.monotonic() - begin, 'state': batch['state'], 'counts': batch['counts']})
                if batch['state'] == 'COMPLETED':
                    break
                assert batch['state'] == 'RUNNING', 'mixed import paused'
                time.sleep(5)
            report['importFinal'] = {'state': batch['state'], 'counts': batch['counts']}
            assert batch['state'] == 'COMPLETED' and batch['counts']['IMPORTED'] == 100
        actual = owner.call('GET', path + '/qsos?size=1')['total']
        report['actualTotal'] = actual
        assert report['failedResponses'] == 0 and actual == before + 100 + (100 if mixed else 0)
        ids = {row['qsoId'] for row in responses}
        assert len(ids) == 100
        for row in responses:
            qso = owner.call('GET', path + '/qsos/' + row['qsoId'])
            assert qso['createdBy'] == credentials[f"writer{row['writer']}"]['name']
            assert not qso['auditPending'] and not qso['referencePending']
            assert qso['call'] == f"BG4W{row['writer']}{row['index']:02}"
        today = datetime.now(timezone.utc).date().isoformat()
        report['qsoAuditEvents'] = owner.call('GET', path + f'/audit?from={today}&to={today}&resource=Qso&size=1')['total']
        assert report['qsoAuditEvents'] == actual
        report['passed'] = True
        print('PASS', label, report['submissionLatency'], flush=True)
    except Exception as error:
        report['error'] = {'type': type(error).__name__, 'message': str(error)}
        raise
    finally:
        report['importProgress'] = import_progress
        report['resources'] = sampler.finish()
        write(output, report)


if __name__ == '__main__':
    import argparse
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=['prepare', 'writers', 'mixed'])
    parser.add_argument('--main', action='store_true', help='write into the already measured 10000-QSO main instance')
    args = parser.parse_args()
    if args.mode == 'prepare':
        prepare(args.main)
    else:
        run(args.mode == 'mixed', args.main)
