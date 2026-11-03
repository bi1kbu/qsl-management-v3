"""Verify rolling audits on a stopped 8093 baseline clone, never the source volume."""

import argparse
from datetime import datetime, timezone
import hashlib
import json
import os
import secrets
import socket
import time

os.environ['QSL_M702_PROFILE'] = 'upgrade'
from m7_02_env import (API, BASE, CONSOLE, CREDENTIALS, IMAGE, JAVA_ENTRYPOINT,
                      DATABASE_ARGUMENTS, LABEL, POINTER, PRIVATE, ROOT, VERSION,
                      Client, docker, health, read, ready, target, write)
from m7_02_measure import audit_size, verify_sample

BASELINE = ROOT / '.dev/m7-02'


def clone():
    assert not POINTER.exists(), 'upgrade clone already identified; do not overwrite'
    source = read(BASELINE / 'environment.json')
    info = json.loads(docker('inspect', source['container']))[0]
    assert not info['State']['Running'] and info['Config']['Labels'][LABEL] == source['runId']
    assert source['container'] == source['volume'] and source['container'].startswith('qsl-m7-02-')
    assert [m['Name'] for m in info['Mounts'] if m['Destination'] == '/root/.halo2'] == [source['volume']]
    with socket.socket() as probe:
        assert probe.connect_ex(('127.0.0.1', 8093)) != 0
    run_id = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ').lower() + '-' + secrets.token_hex(4)
    name = 'qsl-m7-02-' + run_id
    assert name not in docker('volume', 'ls', '--format', '{{.Name}}').splitlines()
    p = {'base': BASE, 'runId': run_id, 'container': name, 'volume': name,
         'stage': 'cloning', 'baselineVolume': source['volume']}
    write(POINTER, p)
    docker('volume', 'create', '--label', LABEL + '=' + run_id, name)
    docker('run', '--rm', '--network', 'none', '-v', source['volume'] + ':/source:ro',
           '-v', name + ':/target', '--entrypoint', 'sh', IMAGE, '-c', 'cp -a /source/. /target/')
    write(CREDENTIALS, read(BASELINE / 'credentials.json'))
    fixture = read(BASELINE / 'fixture.json')
    fixture['runId'] = run_id
    write(PRIVATE / 'fixture.json', fixture)
    docker('run', '-d', '--name', name, '--label', LABEL + '=' + run_id,
           '--cpus', '2', '--memory', '4g', '--memory-swap', '4g',
           '-p', '127.0.0.1:8093:8090', '-v', name + ':/root/.halo2',
           '-e', 'JVM_OPTS=-Xms256m -Xmx2g', '--entrypoint', 'sh', IMAGE,
           '-c', JAVA_ENTRYPOINT, '--halo.external-url=http://localhost:8093', *DATABASE_ARGUMENTS)
    target()
    health()
    print('PASS isolated baseline clone:', name, flush=True)


def install(probe):
    p, _ = target()
    admin = Client(read(CREDENTIALS)['admin'])
    jar = ROOT / 'build/libs' / f'qsl-management-{VERSION}{"-halo-test" if probe else ""}.jar'
    raw = jar.read_bytes()
    boundary = 'm702-' + secrets.token_hex(16)
    body = (f'--{boundary}\r\nContent-Disposition: form-data; name="source"\r\n\r\nFILE\r\n'
            f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{jar.name}"\r\n'
            'Content-Type: application/java-archive\r\n\r\n').encode('utf-8')
    body += raw + f'\r\n--{boundary}--\r\n'.encode('ascii')
    admin.call('POST', CONSOLE + '/plugins/qsl-management/upgrade', body, expected=(200, 201),
               media='multipart/form-data; boundary=' + boundary)
    docker('restart', '-t', '30', p['container'])
    health()
    admin = Client(read(CREDENTIALS)['admin'])
    ready(admin)
    p['stage'] = 'probe' if probe else 'ordinary'
    p['artifactSha256'] = hashlib.sha256(raw).hexdigest()
    write(POINTER, p)
    print('PASS upgraded clone:', p['stage'], flush=True)


def probes():
    p, _ = target()
    assert p['stage'] == 'probe'
    admin = Client(read(CREDENTIALS)['admin'])
    results = {}
    stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')
    for name, group in [('rolling-retention', 'qslm604probe'), ('audit-concurrency-recovery', 'qslauditprobe')]:
        status, value, duration, _ = admin.raw('POST', f'/apis/console.api.{group}.halo.run/v1alpha1/verify',
                                             {}, timeout=600)
        write(PRIVATE / (name + '.json'), value)
        results[name] = {'status': status, 'seconds': duration, 'report': value}
        write(ROOT / 'docs/delivery/evidence' / ('m7-02-shard-platform-' + p['runId'] + '-' + stamp + '.json'),
              {'runId': p['runId'], 'artifactSha256': p['artifactSha256'], 'results': results})
        assert status == 200 and value['passed'], 'native probe failed; private and evidence report saved'
        print('PASS', name, len(value['checks']), 'checks', flush=True)


def resume():
    p, _ = target()
    assert p['stage'] == 'ordinary'
    credentials = read(CREDENTIALS)
    admin = Client(credentials['admin'])
    ready(admin)
    assert admin.raw('GET', '/apis/console.api.qslauditprobe.halo.run/v1alpha1/result')[0] == 404
    restart_cases = [check['evidence'] for check in read(PRIVATE / 'audit-concurrency-recovery.json')['checks']
                     if check.get('evidence', {}).get('pendingLeftForActualRestart')]
    assert len(restart_cases) == 1
    case = restart_cases[0]
    card_path = API + '/instances/' + case['callsignId'] + '/cards/' + case['cardId']
    pending_card = admin.call('GET', card_path + '/status')
    assert pending_card['auditPending'] and pending_card['version'] == case['version']
    for field in ('createdAt', 'createdBy', 'updatedAt', 'updatedBy'):
        assert pending_card[field] == case[field]
    repaired = admin.call('POST', card_path + '/retry-audit')
    assert not repaired['auditPending']
    assert {k: v for k, v in pending_card.items() if k not in ('version', 'auditPending')} == {
        k: v for k, v in repaired.items() if k not in ('version', 'auditPending')}
    assert admin.call('POST', card_path + '/retry-audit') == repaired
    audit = admin.call('GET', API + '/instances/' + case['callsignId'] + '/audit?date='
                       + case['eventDate'] + '&objectId=' + case['cardId'] + '&size=20')
    assert audit['total'] == 1 and audit['items'][0]['id'] == case['eventId']
    assert audit['items'][0]['occurredAt'] == case['createdAt']
    assert audit['items'][0]['actor'] == case['createdBy']
    print('PASS actual process restart retained pending card and exact audit identity', flush=True)
    owner = Client(credentials['owner'])
    fixture = read(PRIVATE / 'fixture.json')
    path = API + '/instances/' + fixture['main']['callsignId']
    batches = owner.call('GET', path + '/imports?size=20')['items']
    paused = [b for b in batches if b['state'] == 'PAUSED']
    assert len(paused) == 1, 'expected one manually resumable stopped import'
    before = owner.call('GET', path + '/qsos?size=1')['total']
    item = paused[0]
    batch_path = path + '/imports/' + item['id']
    owner.call('POST', batch_path + '/continue', {'version': item['version']})
    started = time.monotonic()
    while time.monotonic() - started < 1800:
        current = owner.call('GET', batch_path)
        if current['state'] == 'COMPLETED':
            break
        assert current['state'] in ('PREPARING', 'RUNNING'), 'resumed import paused unexpectedly'
        print('upgrade resume', current['counts'], flush=True)
        time.sleep(10)
    else:
        raise TimeoutError('upgrade resume did not finish')
    assert owner.call('GET', path + '/qsos?size=1')['total'] == 5000
    verified = verify_sample(owner, fixture, 5000)
    write(ROOT / 'docs/delivery/evidence' / ('m7-02-upgrade-resume-' + p['runId'] + '.json'),
          {'passed': True, 'runId': p['runId'], 'beforeQso': before, 'afterQso': 5000,
           'manualResumeAfterRestart': True, 'batch': current, 'sample': verified,
           'seconds': time.monotonic() - started, 'ordinaryProbesUnavailable': True,
           'actualRestartCardAuditRecoveredWithoutBusinessChanges': True})
    print('PASS ordinary upgrade resumed baseline import to 5000', flush=True)


def stop_audit():
    p, _ = target()
    docker('stop', '-t', '60', p['container'])
    directory = PRIVATE / ('cold-' + datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ'))
    (directory / 'input').mkdir(parents=True)
    docker('cp', p['container'] + ':/root/.halo2/db/halo.mv.db', str(directory / 'input/halo.mv.db'))
    documents = audit_size(directory)
    write(ROOT / 'docs/delivery/evidence' / ('m7-02-upgrade-audits-' + p['runId'] + '.json'),
          {'runId': p['runId'], 'documents': documents, 'stoppedVolumeRetained': True})
    print('PASS upgrade clone stopped and retained:', len(documents), 'audit documents', flush=True)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=['clone', 'probe-install', 'probes', 'ordinary-install', 'resume', 'stop-audit'])
    mode = parser.parse_args().mode
    {'clone': clone, 'probe-install': lambda: install(True), 'probes': probes,
     'ordinary-install': lambda: install(False), 'resume': resume, 'stop-audit': stop_audit}[mode]()
