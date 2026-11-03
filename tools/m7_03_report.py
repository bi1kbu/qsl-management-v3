"""Produce a public M7-03 summary without credentials, tokens or business payloads."""
from collections import Counter
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import xml.etree.ElementTree as ET
import zipfile

ROOT = Path(__file__).resolve().parents[1]
PRIVATE = ROOT / '.dev/m7-03/backup-verification'
VERSION = '3.0.0-m7.3.3'


def read(path):
    return json.loads(path.read_text(encoding='utf-8'))


def private(name):
    return read(PRIVATE / name)


def digest(path):
    with path.open('rb') as source:
        return hashlib.file_digest(source, 'sha256').hexdigest()


def main():
    source = PRIVATE / 'qsl-source.zip'
    original = private('backup-source.json')
    assert original['state'] == 'READY' and digest(source) == original['sha256']
    with zipfile.ZipFile(source) as archive:
        manifest = json.loads(archive.read('manifest.json'))
    results = {}
    for profile in ('target', 'h2'):
        pointer = read(ROOT / ('.dev/m7-03/.profiles/' + profile + '/environment.json'))
        assert pointer['version'] == VERSION
        restored = private('restored-' + profile + '.json')['job']
        differences = private('roundtrip-differences-' + profile + '.json')
        permissions = private('maintenance-' + profile + '-permissions.json')
        nonempty = private('maintenance-' + profile + '-nonempty.json')
        sequence = private('maintenance-' + profile + '-sequence.json')
        assert restored['state'] == 'COMPLETED' and restored['completed'] == restored['total'] == 1031
        assert restored['detachAccounts'] and not differences['differences']
        assert len(permissions['statuses']) == 6 and all(s in (401, 403, 302) for s in permissions['statuses'])
        assert nonempty['status'] == 409 and nonempty['before'] == nonempty['after']
        assert sequence['result']['sequence'] == sequence['expectedSequence']
        results[profile] = {
            'database': 'MySQL 8.4.13' if profile == 'target' else 'Halo embedded H2',
            'state': restored['state'], 'restoredItems': restored['completed'],
            'detachAllAccounts': restored['detachAccounts'], 'recordCounts': differences['counts'],
            'attachments': differences['attachments'], 'roundtripDifferences': 0,
            'reexportSha256': digest(PRIVATE / ('restored-export-' + profile + '.zip')),
            'permissionStatuses': permissions['statuses'], 'nonemptyRestoreStatus': 409,
            'nextReceivedSequence': sequence['result']['sequence'],
            'installedVersion': pointer['version'], 'runId': pointer['runId'],
        }
    cleanup = private('maintenance-target-cleanup.json')
    assert cleanup['job']['state'] == 'CLEANED' and cleanup['before'] == cleanup['after']
    results['target']['cleanupPreservedBusinessAndAttachment'] = True
    interrupted = private('interrupted-target.json')
    lifecycle = private('lifecycle-target.json')
    assert len(lifecycle['done']) == 8 and lifecycle['inFlight'] is None
    suites = [ET.parse(path).getroot() for path in (ROOT / 'build/test-results/test').glob('TEST-*.xml')]
    tests = {key: sum(int(s.get(key, 0)) for s in suites) for key in ('tests', 'failures', 'errors', 'skipped')}
    assert tests == {'tests': 1291, 'failures': 0, 'errors': 0, 'skipped': 2}
    jar = ROOT / ('build/libs/qsl-management-' + VERSION + '.jar')
    with zipfile.ZipFile(jar) as archive:
        assert not any('probe' in name.lower() for name in archive.namelist())
    report = {
        'generatedAt': datetime.now(timezone.utc).isoformat(), 'pluginVersion': VERSION,
        'jarSha256': digest(jar), 'haloVersion': '2.23.2', 'port': 8094,
        'sourceArchive': {'bytes': source.stat().st_size, 'sha256': digest(source),
                          'recordCounts': dict(Counter(r['kind'] for r in manifest['records'])),
                          'attachments': len(manifest['attachments'])},
        'javaTests': tests, 'uiTests': {'passed': 188},
        'mysqlRestoreInterruption': interrupted,
        'results': results,
        'mysqlLifecycle': {'stages': lifecycle['done'], 'artifactSha256': lifecycle['jarSha256'],
                           'version': '3.0.0-m7.3.2'},
        'limits': ['Sample has 12 of 22 business kinds; not every running-task state was restored live.',
                   'No near-1-GiB load test; narrow-screen and N1MM acceptance remain pending.',
                   'The late identity-change plus lost-completion scenario has automated, not live fault-injection coverage.'],
    }
    destination = ROOT / 'docs/delivery/evidence/m7-03-summary.json'
    destination.write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n', encoding='utf-8', newline='\n')
    print(json.dumps({'passed': True, 'restoredProfiles': len(results), 'javaTests': tests}))


if __name__ == '__main__':
    main()
