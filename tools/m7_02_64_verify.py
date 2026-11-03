"""Verify the 64-event upgrade on the completed CPU fixture; never the clean timing fixture."""

from datetime import datetime, timezone
import hashlib
import os
import secrets
import zipfile

assert os.environ.get('QSL_M702_PROFILE') == 'mysql-cpu'
import m7_02_env as env
from m7_02_env import API, CONSOLE, CREDENTIALS, POINTER, PRIVATE, ROOT, Client, docker, health, read, target, write
from m7_02_mysql import sql

VERSION = '3.0.0-m7.2.1'


def install(admin, p, probe):
    jar = ROOT / 'build/libs' / f'qsl-management-{VERSION}{"-halo-test" if probe else ""}.jar'
    with zipfile.ZipFile(jar) as archive:
        assert any('ProbeEndpoint' in name for name in archive.namelist()) == probe
    raw = jar.read_bytes()
    boundary = 'm70264-' + secrets.token_hex(16)
    body = (f'--{boundary}\r\nContent-Disposition: form-data; name="source"\r\n\r\nFILE\r\n'
            f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{jar.name}"\r\n'
            'Content-Type: application/java-archive\r\n\r\n').encode('utf-8')
    body += raw + f'\r\n--{boundary}--\r\n'.encode('ascii')
    admin.call('POST', CONSOLE + '/plugins/qsl-management/upgrade', body, expected=(200, 201),
               media='multipart/form-data; boundary=' + boundary)
    docker('restart', '-t', '30', p['container'])
    health()
    admin = Client(read(CREDENTIALS)['admin'])
    env.VERSION = VERSION
    env.ready(admin)
    p.update(stage='64-probe' if probe else '64-ordinary', artifactSha256=hashlib.sha256(raw).hexdigest())
    write(POINTER, p)
    return admin


def main():
    p, _ = target()
    assert p['stage'] == 'cpu-probe'
    assert list(PRIVATE.glob('cpu-*/checks.json')), 'sampling must have finished'
    fixture, credentials = read(PRIVATE / 'fixture.json'), read(CREDENTIALS)
    owner, admin = Client(credentials['owner']), Client(credentials['admin'])
    path = API + '/instances/' + fixture['main']['callsignId']
    total = owner.call('GET', path + '/qsos?size=1')['total']
    assert 1000 <= total <= 5000
    batches = owner.call('GET', path + '/imports?size=20')['items']
    assert all(b['state'] in ('COMPLETED', 'PAUSED') for b in batches)
    before = [owner.call('GET', path + '/qsos?size=20&page=' + str(page)) for page in (1, 2, 3)]
    query = "SELECT name,SHA2(data,256) FROM extensions WHERE name LIKE '%/dailyaudits/%' AND JSON_LENGTH(CONVERT(data USING utf8mb4),'$.spec.entries')>=64 ORDER BY name"
    old = sql(p, query)
    assert old.strip(), 'existing larger shards required'
    report = {'runId': p['runId'], 'passed': False, 'version': VERSION, 'checks': {}, 'platform': {},
              'diagnosticQsoCount': total, 'partialDiagnosticTaskPreserved': True}
    output = ROOT / 'docs/delivery/evidence' / ('m7-02-64-platform-' + p['runId'] + '.json')
    try:
        admin = install(admin, p, True)
        report['checks']['existingLargerShardsUnchangedAfterUpgrade'] = sql(p, query) == old
        for name, group in [('rolling-retention', 'qslm604probe'), ('audit-concurrency-recovery', 'qslauditprobe')]:
            status, value, elapsed, _ = admin.raw('POST', f'/apis/console.api.{group}.halo.run/v1alpha1/verify', {}, timeout=600)
            report['platform'][name] = {'status': status, 'seconds': elapsed, 'report': value}
            write(output, report)
            assert status == 200 and value['passed'], 'native probe failed; evidence saved'
            print('PASS 64-event native', name, len(value['checks']), flush=True)
        cases = [c['evidence'] for c in report['platform']['audit-concurrency-recovery']['report']['checks']
                 if c.get('evidence', {}).get('pendingLeftForActualRestart')]
        assert len(cases) == 1
        case = cases[0]
        admin = install(admin, p, False)
        card_path = API + '/instances/' + case['callsignId'] + '/cards/' + case['cardId']
        pending = admin.call('GET', card_path + '/status')
        assert pending['auditPending'] and pending['version'] == case['version']
        repaired = admin.call('POST', card_path + '/retry-audit')
        assert not repaired['auditPending']
        assert {k:v for k,v in pending.items() if k not in ('version','auditPending')} == {k:v for k,v in repaired.items() if k not in ('version','auditPending')}
        assert admin.call('POST', card_path + '/retry-audit') == repaired
        audit = admin.call('GET', API + '/instances/' + case['callsignId'] + '/audit?date=' + case['eventDate'] + '&objectId=' + case['cardId'] + '&size=20')
        assert audit['total'] == 1 and audit['items'][0]['id'] == case['eventId']
        assert audit['items'][0]['occurredAt'] == case['createdAt'] and audit['items'][0]['actor'] == case['createdBy']
        report['checks']['pendingAuditRecoveredAfterActualRestart'] = True
        report['checks']['ordinaryProbeUnavailable'] = all(admin.raw('GET', route)[0] == 404 for route in (
            '/apis/console.api.qslauditprobe.halo.run/v1alpha1/result', '/apis/console.api.qslm702cpu.halo.run/v1alpha1/result'))
        owner = Client(credentials['owner'])
        report['checks']['existingQsoSampleUnchanged'] = before == [owner.call('GET', path + '/qsos?size=20&page=' + str(page)) for page in (1, 2, 3)]
        report['checks']['partialImportStillPaused'] = [(b['id'], b['state']) for b in batches] == [(b['id'], b['state']) for b in owner.call('GET', path + '/imports?size=20')['items']]
        current = dict(line.split('\t') for line in sql(p, query).splitlines())
        report['checks']['allOldClosedShardHashesRetained'] = all(current.get(k) == v for k,v in (line.split('\t') for line in old.splitlines()))
        report['artifactSha256'] = p['artifactSha256']
        report['at'] = datetime.now(timezone.utc).isoformat()
        assert all(report['checks'].values())
        report['passed'] = True
        print('PASS upgrade, native probes, actual restart and ordinary package', flush=True)
    finally:
        write(output, report)


if __name__ == '__main__':
    main()
