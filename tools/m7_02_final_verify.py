"""Read back completed M7-02 workloads, then cold-restart only the retained 8093 target."""

import csv
from datetime import datetime, timezone
import hashlib
import json
import time
import zipfile

from m7_02_env import (
    API, CREDENTIALS, JAR, PRIVATE, ROOT, PROFILE, MYSQL_PROFILE, Client, docker, health, read, ready, target, write,
)
from m7_02_measure import Resources, audit_size, base


def main():
    environment, initial = target()
    assert initial['State']['Running']
    assert hashlib.sha256(JAR.read_bytes()).hexdigest() == environment['artifactSha256']
    with zipfile.ZipFile(JAR) as archive:
        assert not any('ProbeEndpoint' in name or 'AuditProbeSupport' in name for name in archive.namelist())
    fixture, credentials = read(PRIVATE / 'fixture.json'), read(CREDENTIALS)
    writers = read(PRIVATE / 'writers.json')
    assert fixture['runId'] == writers['runId'] == environment['runId']
    paths = {'main': base(fixture), 'writers': API + '/instances/' + writers['instance']['callsignId'],
             'other': base(fixture, 'other')}
    expected = {'main': 10300, 'writers': 300, 'other': 10}
    batches_expected = {'main': 4, 'writers': 1, 'other': 0}
    saved = [(paths['main'], row) for page in read(PRIVATE / 'main-before-writes.json') for row in page['items']]
    for label in ('writers', 'mixed', 'writers-main', 'mixed-main'):
        matches = [p for p in PRIVATE.glob(label + '-*') if p.is_dir()
                   and p.name.removeprefix(label + '-')[0].isdigit()]
        assert len(matches) == 1, 'expected exactly one completed workload per scenario'
        for number in range(5):
            for result in read(matches[0] / f'writer-{number}.json'):
                assert result['status'] == 201
                row = result['response']
                assert row['createdBy'] == credentials[f'writer{number}']['name']
                saved.append((paths['main' if label.endswith('-main') else 'writers'], row))
    assert len(saved) == 460 and len({row['qsoId'] for _, row in saved}) == 460
    stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')
    directory = PRIVATE / ('final-' + stamp)
    directory.mkdir(exist_ok=False)
    report = {'runId': environment['runId'], 'profile': PROFILE, 'passed': False, 'ordinaryArtifactSha256': environment['artifactSha256'],
              'initialStartedAt': initial['State']['StartedAt'], 'expectedTotals': expected,
              'originalRows': 60, 'manualWriteRows': 400}
    output = ROOT / 'docs/delivery/evidence' / ('m7-02-final-' + stamp + '.json')

    def readback():
        owner = Client(credentials['owner'])
        for path, original in saved:
            current = owner.call('GET', path + '/qsos/' + original['qsoId'])
            assert current == original, 'saved QSO response changed: ' + original['qsoId']
            assert not current['auditPending'] and not current['referencePending']
        results = {}
        for label, path in paths.items():
            assert owner.call('GET', path + '/qsos?size=1')['total'] == expected[label]
            batches = owner.call('GET', path + '/imports?size=100')['items']
            assert len(batches) == batches_expected[label]
            for batch in batches:
                assert batch['state'] == 'COMPLETED'
                original = owner.call('GET', path + '/imports/' + batch['id'] + '/original')
                assert original['attachmentExists'] and original['fileExists']
            end = datetime.now(timezone.utc).date().isoformat()
            audits = owner.call('GET', path + f'/audit?from=2026-11-01&to={end}&resource=Qso&size=1')
            assert audits['total'] == expected[label]
            results[label] = {'qsoCount': expected[label], 'qsoAuditCount': audits['total'],
                              'completedImports': len(batches), 'originalsPresent': True}
        reader = Client(credentials['reader'])
        assert reader.call('GET', paths['main'] + '/qsos?size=1')['total'] == 10300
        assert reader.raw('GET', paths['other'] + '/qsos?size=1')[0] == 403
        for number in range(5):
            client = Client(credentials[f'writer{number}'])
            for label in ('main', 'writers'):
                assert client.call('GET', paths[label] + '/qsos?size=1')['total'] == expected[label]
            assert client.raw('GET', paths['other'] + '/qsos?size=1')[0] == 403
            assert client.raw('GET', paths['main'] + f'/audit?from=2026-11-01&to={end}&size=1')[0] == 403
        return results

    try:
        report['afterDockerRecovery'] = readback()
        print('PASS 460 saved responses, 10610 QSO/audit counts, tasks, originals and permissions', flush=True)
        write(directory / 'before.json', report['afterDockerRecovery'])
        if MYSQL_PROFILE:
            from m7_02_mysql import capture_restart
            started = capture_restart(environment, directory / 'mysql-cold', report)
        else:
            database = directory / 'input'
            database.mkdir()
            docker('stop', '-t', '30', environment['container'])
            try:
                report['stoppedState'] = target()[1]['State']
                assert not report['stoppedState']['OOMKilled']
                docker('cp', environment['container'] + ':/root/.halo2/db/halo.mv.db', str(database / 'halo.mv.db'))
                report['stoppedDatabaseBytes'] = (database / 'halo.mv.db').stat().st_size
            finally:
                started = time.monotonic()
                docker('start', environment['container'])
        health()
        report['healthReadySeconds'] = time.monotonic() - started
        ready(Client(credentials['admin']))
        report['freshPluginReadySeconds'] = time.monotonic() - started
        report['afterControlledRestart'] = readback()
        report['allReadbackSeconds'] = time.monotonic() - started
        assert report['afterControlledRestart'] == report['afterDockerRecovery']
        events = []
        if MYSQL_PROFILE:
            for line in (directory / 'mysql-cold/audit.tsv').read_text(encoding='utf-8').splitlines():
                events.extend(json.loads(bytes.fromhex(line.split('\t')[2]))['spec']['entries'])
        else:
            report['auditDocuments'] = audit_size(directory)
            with (directory / 'result/audit.csv').open(encoding='utf-8', newline='') as handle:
                for row in csv.DictReader(handle):
                    events.extend(json.loads(bytes.fromhex(row['PAYLOAD']))['spec']['entries'])
        qsos = [event for event in events if event['resource'] == 'Qso']
        assert len(qsos) == 10610 and len({event['id'] for event in qsos}) == 10610
        assert len({event['objectId'] for event in qsos}) == 10610
        by_object = {event['objectId']: event for event in qsos}
        for _, row in saved:
            event = by_object[row['qsoId']]
            assert event['callsignId'] == row['callsignId'] and event['actor'] == row['createdBy']
        report.update(passed=True, uniqueQsoAuditEvents=10610, uniqueAuditedQsoIds=10610,
                      sampleAuditActorsMatch=True, resourceSnapshot=Resources(environment['container']).snapshot())
        print('PASS final controlled restart; 10610 unique QSO audit events; ordinary package unchanged', flush=True)
    except Exception as error:
        report['error'] = {'type': type(error).__name__, 'message': str(error)}
        raise
    finally:
        write(output, report)


if __name__ == '__main__':
    main()
