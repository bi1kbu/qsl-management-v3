"""Measure ordinary business APIs on the guarded M7-02 8093 environment."""

import argparse
import csv
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone
import hashlib
import math
import secrets
import statistics
import threading
import time
import uuid
import yaml

from m7_02_env import (API, CONSOLE, CREDENTIALS, PRIVATE, ROOT, Client, docker,
                       health, read, ready, target, write, PROFILE, MYSQL_PROFILE)
from m3_02_smoke import multipart
from m0_recovery import IMAGE

FIXTURE = PRIVATE / 'fixture.json'


def prepare():
    environment, _ = target()
    credentials = read(CREDENTIALS)
    admin = Client(credentials['admin'])
    for name, role in [('owner', 'qsl-management-callsign-admin'), ('reader', 'qsl-management-operator')]:
        if name not in credentials:
            credentials[name] = {'name': 'm702-' + name, 'password': 'M702!' + secrets.token_hex(20)}
            write(CREDENTIALS, credentials)
        user = credentials[name]
        status = admin.raw('GET', '/api/v1alpha1/users/' + user['name'])[0]
        if status == 404:
            admin.call('POST', CONSOLE + '/users', {**user, 'displayName': user['name'],
                       'email': user['name'] + '@example.invalid', 'roles': [role]}, expected=(200, 201))
        else:
            assert status == 200
    owner = Client(credentials['owner'])
    if not FIXTURE.exists():
        write(FIXTURE, {'runId': environment['runId'], 'requests': {
            label: str(uuid.uuid4()) for label in ('main', 'other', 'grant')}})
    fixture = read(FIXTURE)
    assert fixture['runId'] == environment['runId']
    for label, callsign in [('main', 'BI1M702'), ('other', 'BI1M702B')]:
        if label not in fixture:
            fixture[label] = owner.call('POST', API + '/instances',
                {'requestId': fixture['requests'][label], 'callsign': callsign}, expected=(201,))
            write(FIXTURE, fixture)
    if 'grant' not in fixture:
        fixture['grant'] = owner.call('POST', base(fixture) + '/grants',
            {'requestId': fixture['requests']['grant'], 'username': credentials['reader']['name'],
             'p01': 'READ', 'p02': 'READ', 'p03': 'READ'}, expected=(201,))
        write(FIXTURE, fixture)
    reader = Client(credentials['reader'])
    assert reader.raw('GET', base(fixture, 'other') + '/qsos')[0] == 403
    # Small independent data set, with persisted request identities for preparation retries.
    if 'otherRequests' not in fixture:
        fixture['otherRequests'] = [str(uuid.uuid4()) for _ in range(10)]
        write(FIXTURE, fixture)
    for index, request_id in enumerate(fixture['otherRequests']):
        owner.call('POST', base(fixture, 'other') + '/qsos', {'requestId': request_id,
            'activityId': fixture['other']['defaultActivity']['activityId'],
            'qsoDate': '2026-01-01', 'timeOn': f'00:{index:02}:00',
            'stationCallsign': 'BI1M702B', 'call': f'BG4O{index:03}',
            'mode': 'SSB', 'band': '20m', 'myCity': 'Isolation A', 'qth': 'Isolation B'}, expected=(201,))
    assert owner.call('GET', base(fixture, 'other') + '/qsos?size=1')['total'] == 10
    print('PASS prepared main instance, isolated 10-QSO instance and read-only sharing', flush=True)


def base(fixture, label='main'):
    return API + '/instances/' + fixture[label]['callsignId']


def dataset(first, last, station='BI1M702'):
    rows = []
    for number in range(first, last + 1):
        when = datetime(2026, 1, 1, tzinfo=timezone.utc) + timedelta(minutes=number - 1)
        fields = {'STATION_CALLSIGN': station, 'CALL': f'BG4P{number % 100:03}',
                  'QSO_DATE': when.strftime('%Y%m%d'), 'TIME_ON': when.strftime('%H%M%S'),
                  'MODE': 'SSB' if number % 2 else 'FT8', 'BAND': '20m' if number % 2 else '40m',
                  'FREQ': '14.200' if number % 2 else '7.074', 'MY_CITY': 'Test Site A', 'QTH': 'Test Site B',
                  'COMMENT': f'M7-02 deterministic row {number:05}'}
        rows.append(''.join(f'<{key}:{len(value)}>{value}' for key, value in fields.items()) + '<EOR>\n')
    return ('M7-02 synthetic performance data\n<ADIF_VER:5>3.1.8<EOH>\n' + ''.join(rows)).encode('ascii')


def percentile(values):
    ordered = sorted(values)
    return {'samples': len(values), 'medianMs': round(statistics.median(ordered) * 1000, 3),
            'p95Ms': round(ordered[math.ceil(len(ordered) * .95) - 1] * 1000, 3),
            'maximumMs': round(max(ordered) * 1000, 3)}


class Resources:
    def __init__(self, container):
        self.container = container
        self.samples = []
        self.errors = []
        self.stop = threading.Event()
        self.thread = threading.Thread(target=self.loop, daemon=True)

    def snapshot(self):
        if MYSQL_PROFILE:
            from m7_02_mysql import resource_snapshot
            return resource_snapshot(self.container)
        values = docker('exec', self.container, 'sh', '-c',
            'cat /sys/fs/cgroup/memory.current /sys/fs/cgroup/memory.peak; '
            "awk '/VmRSS:|VmHWM:/ {print $2}' /proc/1/status; "
            "du -b /root/.halo2/db/halo.mv.db | cut -f1; "
            "awk '/usage_usec|nr_throttled|throttled_usec/ {print $2}' /sys/fs/cgroup/cpu.stat").splitlines()
        return dict(zip(['containerCurrentBytes', 'containerPeakSinceBootBytes',
                         'processHwmKiB', 'processRssKiB', 'databaseFileBytes',
                         'cpuUsageMicroseconds', 'cpuThrottledPeriods', 'cpuThrottledMicroseconds'], map(int, values)))

    def loop(self):
        while not self.stop.is_set():
            try:
                self.samples.append({'at': datetime.now(timezone.utc).isoformat(), **self.snapshot()})
            except Exception as error:
                self.errors.append(type(error).__name__)
            self.stop.wait(5)

    def start(self):
        self.thread.start()

    def finish(self):
        self.stop.set()
        self.thread.join(timeout=30)
        assert not self.thread.is_alive(), 'resource sampler did not stop'
        result = {'intervalSeconds': 5, 'samples': self.samples, 'errors': self.errors}
        if MYSQL_PROFILE and self.samples:
            percentages = []
            reset_intervals = 0
            for before, after in zip(self.samples, self.samples[1:]):
                elapsed = (datetime.fromisoformat(after['at']) - datetime.fromisoformat(before['at'])).total_seconds()
                if any(after['services'][name]['cpuUsageMicroseconds'] < before['services'][name]['cpuUsageMicroseconds']
                       for name in ('halo', 'mysql')):
                    reset_intervals += 1
                    after['cpuCounterReset'] = True
                    continue
                value = (after['cpuUsageMicroseconds'] - before['cpuUsageMicroseconds']) / (elapsed * 2_000_000) * 100
                after['cpuPercentOf2Cores'] = value
                percentages.append(value)
            result['combinedUsage'] = {
                'cpuIntervalMaximumPercent': max(percentages) if percentages else None,
                'cpuIntervalMeanPercent': statistics.mean(percentages) if percentages else None,
                'cpuIntervalsAbove75Percent': sum(value > 75 for value in percentages),
                'cpuMeasuredIntervals': len(percentages),
                'cpuCounterResetIntervals': reset_intervals,
                'memorySampleMaximumPercent': max(row['memoryPercentOf2GiB'] for row in self.samples),
                'memorySamplesAbove75Percent': sum(row['memoryPercentOf2GiB'] > 75 for row in self.samples),
                'oomKillsSinceBoot': {name: max(row['services'][name]['oomKills'] for row in self.samples)
                                     for name in ('halo', 'mysql')},
            }
        if MYSQL_PROFILE:
            import json
            p = read(PRIVATE / 'environment.json')
            assert p['container'] == self.container
            result['finalContainerStates'] = {}
            for name, container in [('halo', p['container']), ('mysql', p['databaseContainer'])]:
                state = json.loads(docker('inspect', container))[0]['State']
                result['finalContainerStates'][name] = {key: state[key] for key in ('Running', 'OOMKilled', 'ExitCode')}
            result['resourceCollectionPassed'] = (not self.errors and len(self.samples) >= 2
                and all(state['Running'] and not state['OOMKilled'] for state in result['finalContainerStates'].values()))
        return result


def queries(client, fixture, total, repetitions=20):
    path = base(fixture) + '/qsos?size=20'
    cases = {'first': '&page=1', 'middle': '&page=' + str(max(1, math.ceil(total / 40))),
             'last': '&page=' + str(max(1, math.ceil(total / 20))),
             'modeBand': '&mode=SSB&band=20m', 'exactCall': '&call=bg4p010',
             'date': '&from=2026-01-01&to=2026-01-01', 'empty': '&call=BG4NONE'}
    counts = {'first': total, 'middle': total, 'last': total, 'modeBand': math.ceil(total / 2),
              'exactCall': sum(n % 100 == 10 for n in range(1, total + 1)), 'date': min(total, 1440), 'empty': 0}
    if MYSQL_PROFILE:
        cases['activity'] = '&activityId=' + fixture['main']['defaultActivity']['activityId']
        counts['activity'] = total
    results = {}
    for name, query in cases.items():
        timings = []
        first = None
        for index in range(repetitions + 1):
            status, value, elapsed, size = client.raw('GET', path + query)
            assert status == 200 and value['total'] == counts[name], f'{name} query count/status mismatch'
            assert all(item['callsignId'] == fixture['main']['callsignId'] for item in value['items'])
            if index == 0:
                first = {'milliseconds': elapsed * 1000, 'responseBytes': size}
            else:
                timings.append(elapsed)
        results[name] = {**percentile(timings), 'firstRequest': first, 'matched': counts[name]}
    return results


def audit_size(directory):
    """Only inspect a stopped-container copy, never the live H2 file."""
    assert not MYSQL_PROFILE, 'H2 offline inspection does not apply to MySQL'
    assert directory.resolve().is_relative_to(PRIVATE.resolve())
    database = directory / 'input'
    result = directory / 'result'
    result.mkdir(exist_ok=False)
    config = yaml.safe_load(docker('run', '--rm', '--network', 'none', '--entrypoint', 'cat',
        IMAGE, '/application/BOOT-INF/classes/application.yaml'))['spring']['r2dbc']
    assert all('${' not in str(config[key]) for key in ('username', 'password'))
    sql = "CALL CSVWRITE('/out/audit.csv', 'SELECT NAME, OCTET_LENGTH(DATA) AS BYTES, RAWTOHEX(DATA) AS PAYLOAD FROM EXTENSIONS WHERE NAME LIKE ''%/dailyaudits/%''')"
    docker('run', '--rm', '--network', 'none', '--entrypoint', 'java',
        '--mount', f'type=bind,source={database.resolve()},target=/input,readonly',
        '--mount', f'type=bind,source={result.resolve()},target=/out', IMAGE,
        '-cp', '/application/BOOT-INF/lib/h2-2.4.240.jar', 'org.h2.tools.Shell',
        '-url', 'jdbc:h2:file:/input/halo;ACCESS_MODE_DATA=r;IFEXISTS=TRUE;DB_CLOSE_ON_EXIT=FALSE;MODE=MySQL',
        '-user', str(config['username']), '-password', str(config['password']), '-sql', sql)
    csv.field_size_limit(128 * 1024 * 1024)
    documents = []
    import json
    with (result / 'audit.csv').open(encoding='utf-8', newline='') as handle:
        for row in csv.DictReader(handle):
            payload = bytes.fromhex(row['PAYLOAD'])
            value = json.loads(payload)
            assert value['kind'] == 'DailyAudit' and len(payload) == int(row['BYTES'])
            documents.append({'name': value['metadata']['name'], 'events': len(value['spec']['entries']),
                              'serializedExtensionBytes': len(payload), 'sha256': hashlib.sha256(payload).hexdigest()})
    assert documents, 'no daily audit found in offline copy'
    return documents


def verify_sample(client, fixture, total):
    from decimal import Decimal
    snapshot = []
    for page in sorted({1, max(1, math.ceil(total / 40)), math.ceil(total / 20)}):
        result = client.call('GET', base(fixture) + f'/qsos?size=20&page={page}')
        assert result['total'] == total
        for qso in result['items']:
            when = datetime.fromisoformat(qso['qsoDate'] + 'T' + qso['timeOn'])
            number = int((when - datetime(2026, 1, 1)).total_seconds() / 60) + 1
            assert 1 <= number <= total
            assert qso['call'] == f'BG4P{number % 100:03}' and qso['stationCallsign'] == 'BI1M702'
            assert qso['mode'] == ('SSB' if number % 2 else 'FT8')
            assert qso['band'] == ('20m' if number % 2 else '40m')
            assert Decimal(qso['freq']) == Decimal('14.200' if number % 2 else '7.074')
            assert qso['myCity'] == 'Test Site A' and qso['qth'] == 'Test Site B'
            assert not qso['auditPending'] and qso['importOrigin']
        snapshot.append(result)
    return snapshot


def verify(total, restart=False):
    environment, _ = target()
    fixture = read(FIXTURE)
    assert fixture['runId'] == environment['runId']
    credentials = read(CREDENTIALS)
    owner, admin = Client(credentials['owner']), Client(credentials['admin'])
    report = {'runId': environment['runId'], 'profile': PROFILE, 'total': total, 'restart': restart, 'passed': False}
    stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')
    output = ROOT / 'docs/delivery/evidence' / f'm7-02-verify-{total}-{stamp}.json'
    try:
        before = verify_sample(owner, fixture, total)
        if restart:
            directory = PRIVATE / f'cold-{total}-{stamp}'
            if MYSQL_PROFILE:
                from m7_02_mysql import capture_restart
                begin = capture_restart(environment, directory, report)
            else:
                database = directory / 'input'
                database.mkdir(parents=True, exist_ok=False)
                begin = time.monotonic()
                docker('stop', '-t', '30', environment['container'])
                try:
                    docker('cp', environment['container'] + ':/root/.halo2/db/halo.mv.db', str(database / 'halo.mv.db'))
                finally:
                    report['stopAndCopySeconds'] = time.monotonic() - begin
                    begin = time.monotonic()
                    docker('start', environment['container'])
                report['dockerStartCommandSeconds'] = time.monotonic() - begin
            health()
            report['healthReadySinceCommandSeconds'] = time.monotonic() - begin
            admin = Client(credentials['admin'])
            ready(admin)
            report['freshPluginReadySinceCommandSeconds'] = time.monotonic() - begin
            owner = Client(credentials['owner'])
            after = verify_sample(owner, fixture, total)
            report['indexedSampleVerifiedSinceCommandSeconds'] = time.monotonic() - begin
            assert before == after, 'sample data changed over actual Docker restart'
            if not MYSQL_PROFILE:
                report['auditDocuments'] = audit_size(directory)
        report['sampleRows'] = sum(len(page['items']) for page in before)
        report['queries'] = queries(owner, fixture, total)
        today = datetime.now(timezone.utc).date().isoformat()
        timings = []
        for _ in range(20):
            status, value, duration, _ = owner.raw('GET', base(fixture) + f'/audit?from={today}&to={today}&resource=Qso&size=20')
            assert status == 200 and value['total'] == total, 'one QSO audit event per imported record expected'
            timings.append(duration)
        report['auditQuery'] = {**percentile(timings), 'matchedEvents': total}
        report['auditQueryDurationsSeconds'] = timings
        report['resourceSnapshot'] = Resources(environment['container']).snapshot()
        assert owner.call('GET', base(fixture, 'other') + '/qsos?size=1')['total'] == 10
        reader = Client(credentials['reader'])
        assert reader.raw('GET', base(fixture, 'other') + '/qsos')[0] == 403
        assert reader.call('GET', base(fixture) + '/qsos?size=1')['total'] == total
        report.update(passed=True, isolationPassed=True)
        print('PASS', 'restart' if restart else 'verification', total, flush=True)
    except Exception as error:
        report['error'] = {'type': type(error).__name__, 'message': str(error)}
        raise
    finally:
        write(output, report)


def tier(total, readers):
    environment, _ = target()
    fixture = read(FIXTURE)
    assert fixture['runId'] == environment['runId']
    credentials = read(CREDENTIALS)
    owner = Client(credentials['owner'])
    reader_clients = [Client(credentials['reader']) for _ in range(readers)]
    path = base(fixture)
    previous = owner.call('GET', path + '/qsos?size=1')['total']
    assert (previous, total) in [(0, 1000), (1000, 5000), (5000, 10000)], 'tier requires preceding complete data set'
    stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')
    output = ROOT / 'docs/delivery/evidence' / f'm7-02-tier-{total}-{stamp}.json'
    report = {'runId': environment['runId'], 'profile': PROFILE, 'target': total, 'previous': previous,
              'concurrentReaders': readers, 'passed': False}
    raw = dataset(previous + 1, total)
    assert len(raw) < 16 * 1024 ** 2
    filename = f'm702-{previous + 1}-{total}.adi'
    (PRIVATE / filename).write_bytes(raw)
    report['input'] = {'rows': total - previous, 'bytes': len(raw), 'sha256': hashlib.sha256(raw).hexdigest()}
    sampler = Resources(environment['container'])
    sampler.start()
    read_stop = threading.Event()
    read_results = []
    pool = ThreadPoolExecutor(max_workers=max(1, readers))
    futures = []

    def read_loop(client, number):
        results = []
        while not read_stop.is_set():
            started = time.monotonic()
            try:
                status, value, duration, _ = client.raw('GET', path + '/qsos?size=20&page=1')
            except Exception as error:
                results.append({'reader': number, 'status': 0, 'seconds': time.monotonic() - started,
                                'errorType': type(error).__name__})
                break
            results.append({'reader': number, 'status': status, 'seconds': duration,
                            'observedCount': value.get('total') if isinstance(value, dict) else None,
                            'valid': isinstance(value, dict) and isinstance(value.get('total'), int)
                                and previous <= value['total'] <= total
                                and all(item['callsignId'] == fixture['main']['callsignId'] for item in value.get('items', []))})
            if status != 200:
                break
            # Fixed one-second think time bounds offered load; this is not unlimited throughput.
            read_stop.wait(1)
        return results

    try:
        begin = time.monotonic()
        body, media = multipart(raw, filename, 'ADI')
        status, batch, duration, _ = owner.raw('POST', path + '/imports', body, media=media)
        assert status in (200, 201)
        report.update(batchId=batch['id'], uploadSeconds=duration)
        write(PRIVATE / f'tier-{total}-batch.json', batch)
        status, preview, duration, _ = owner.raw('GET', path + '/imports/' + batch['id'] + '/preview?format=ADI&page=1&size=20')
        write(PRIVATE / f'tier-{total}-preview.json', preview)
        assert status == 200 and preview['invalid'] == 0 and not preview['issues'], 'invalid preview; do not confirm'
        report['previewSeconds'] = duration
        write(output, report)
        for number, client in enumerate(reader_clients):
            futures.append(pool.submit(read_loop, client, number))
        confirm_start = time.monotonic()
        status, confirmed, duration, _ = owner.raw('POST', path + '/imports/' + batch['id'] + '/confirm',
            {'version': batch['version'], 'format': 'ADI', 'activityId': None,
             'sourceLabel': 'M7-02 performance', 'acknowledgeMissingIdentity': True})
        if status != 200:
            write(PRIVATE / f'tier-{total}-confirm-error.json', confirmed)
            raise AssertionError(f'import confirm HTTP {status}; see private response')
        report['confirmResponseSeconds'] = duration
        progress, last_print = [], 0
        report['progress'] = progress
        deadline = time.monotonic() + 3600
        while time.monotonic() < deadline:
            batch = owner.call('GET', path + '/imports/' + batch['id'])
            elapsed = time.monotonic() - confirm_start
            progress.append({'seconds': elapsed, 'state': batch['state'], 'counts': batch['counts']})
            if elapsed - last_print >= 30:
                print(f"PROGRESS {total}: {elapsed:.1f}s {batch['state']} {batch['counts']}", flush=True)
                last_print = elapsed
            if batch['state'] == 'COMPLETED':
                break
            assert batch['state'] in ('PREPARING', 'RUNNING'), 'import unexpectedly paused; inspect batch'
            time.sleep(5)
        assert batch['state'] == 'COMPLETED', 'one-hour observation bound reached; task is NOT cancelled'
        report.update(confirmToObservedCompleteSeconds=time.monotonic() - confirm_start,
                      totalSeconds=time.monotonic() - begin, progress=progress, finalCounts=batch['counts'])
        assert batch['counts'].get('IMPORTED', 0) == total - previous
        assert sum(batch['counts'].values()) == total - previous
        read_stop.set()
        for future in futures:
            read_results.extend(future.result())
        if read_results:
            report['readDuringImport'] = {**percentile([r['seconds'] for r in read_results]),
                'failures': sum(r['status'] != 200 or not r.get('valid', False) for r in read_results),
                'thinkSecondsPerReader': 1}
            assert report['readDuringImport']['failures'] == 0
        report['queries'] = queries(owner, fixture, total)
        assert owner.call('GET', base(fixture, 'other') + '/qsos?size=1')['total'] == 10
        assert Client(credentials['reader']).raw('GET', base(fixture, 'other') + '/qsos')[0] == 403
        original = owner.call('GET', path + '/imports/' + batch['id'] + '/original')
        assert original['attachmentExists'] and original['fileExists'] and original['fileSize'] == len(raw)
        report.update(passed=True, isolationPassed=True, originalBytesPresent=True)
        print(f'PASS tier {total}: {report["confirmToObservedCompleteSeconds"]:.1f}s', flush=True)
    except Exception as error:
        report['error'] = {'type': type(error).__name__, 'message': str(error)}
        raise
    finally:
        read_stop.set()
        pool.shutdown(wait=True)
        if not read_results:
            for future in futures:
                try:
                    read_results.extend(future.result())
                except Exception as error:
                    report.setdefault('readerErrors', []).append(type(error).__name__)
        if read_results and 'readDuringImport' not in report:
            report['readDuringImport'] = {**percentile([r['seconds'] for r in read_results]),
                'failures': sum(r['status'] != 200 or not r.get('valid', False) for r in read_results),
                'thinkSecondsPerReader': 1, 'importIncomplete': True}
        report['resources'] = sampler.finish()
        write(PRIVATE / f'tier-{total}-concurrent-reads.json', read_results)
        write(output, report)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=['prepare', 'tier', 'verify', 'restart'])
    parser.add_argument('--total', type=int, choices=[1000, 5000, 10000])
    parser.add_argument('--readers', type=int, choices=[0, 5], default=0)
    args = parser.parse_args()
    if args.mode == 'prepare':
        prepare()
    elif args.mode == 'tier':
        assert args.total
        tier(args.total, args.readers)
    else:
        assert args.total
        verify(args.total, restart=args.mode == 'restart')
