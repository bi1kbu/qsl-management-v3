"""Cold-clone the completed 64-event fixture and profile a bounded five-writer case."""

import argparse
from datetime import datetime, timezone
import hashlib
import json
import os
import secrets
import time
import zipfile

assert os.environ.get('QSL_M702_PROFILE') in ('mysql-hotspots', 'mysql-read')
from m7_02_env import (API, BASE, CONSOLE, CREDENTIALS, IMAGE, LABEL, POINTER, PRIVATE, ROOT,
                      VERSION, Client, docker, health, read, ready, target, write)
from m7_02_mysql import MYSQL_ARGS, database_ready, start_halo, validate_database
import m7_02_writers as writers

SOURCE = ROOT / '.dev/m7-02-mysql-64'
PROBE = '/apis/console.api.qslm702cpu.halo.run/v1alpha1'


def clone():
    assert not POINTER.exists(), 'new diagnostic clone only'
    source = read(SOURCE / 'environment.json')
    assert source['runId'] == '20261102t073719z-85728568'
    final = read(ROOT / 'docs/delivery/evidence/m7-02-final-20261102T082424Z.json')
    assert final['passed'] and final['runId'] == source['runId']
    halo = json.loads(docker('inspect', source['container']))[0]
    assert halo['Config']['Labels'][LABEL] == source['runId'] and halo['Config']['Image'] == IMAGE
    assert halo['HostConfig']['NanoCpus'] == 1_500_000_000 and halo['HostConfig']['Memory'] == 1024 ** 3
    assert halo['HostConfig']['PortBindings'] == {'8090/tcp': [{'HostIp': '127.0.0.1', 'HostPort': '8093'}]}
    assert [m['Name'] for m in halo['Mounts'] if m['Destination'] == '/root/.halo2'] == [source['volume']]
    validate_database(source, halo)
    PRIVATE.mkdir(exist_ok=True)
    for name in ('credentials.json', 'mysql.env', 'halo.env'):
        (PRIVATE / name).write_bytes((SOURCE / name).read_bytes())
    owner = Client(read(CREDENTIALS)['owner'])
    fixture = read(SOURCE / 'fixture.json')
    path = API + '/instances/' + fixture['main']['callsignId']
    assert owner.call('GET', path + '/qsos?size=1')['total'] == 10300
    assert all(b['state'] == 'COMPLETED' for b in owner.call('GET', path + '/imports?size=20')['items'])
    for name in (source['container'], source['databaseContainer']):
        docker('stop', '-t', '60', name)
        state = json.loads(docker('inspect', name))[0]['State']
        assert not state['Running'] and not state['OOMKilled']
    run_id = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ').lower() + '-' + secrets.token_hex(4)
    name = 'qsl-m7-02-' + run_id
    p = {'base': BASE, 'runId': run_id, 'profile': os.environ['QSL_M702_PROFILE'], 'container': name, 'volume': name,
         'databaseContainer': name + '-mysql', 'databaseVolume': name + '-mysql', 'network': name + '-network',
         'mysqlImage': source['mysqlImage'], 'stage': 'allocated', 'sourceRunId': source['runId'],
         'artifactSha256': source['artifactSha256']}
    for volume in (p['volume'], p['databaseVolume']):
        assert volume not in docker('volume', 'ls', '--format', '{{.Name}}').splitlines()
    write(POINTER, p)
    docker('network', 'create', '--label', LABEL + '=' + run_id, p['network'])
    for key in ('volume', 'databaseVolume'):
        docker('volume', 'create', '--label', LABEL + '=' + run_id, p[key])
        docker('run', '--rm', '--network', 'none', '--cpus', '0.5', '--memory', '128m',
               '-v', source[key] + ':/source:ro', '-v', p[key] + ':/target', '--entrypoint', 'sh', IMAGE,
               '-c', 'cp -a /source/. /target/')
    fixture['runId'] = run_id
    write(PRIVATE / 'fixture.json', fixture)
    docker('run', '-d', '--name', p['databaseContainer'], '--label', LABEL + '=' + run_id,
           '--network', p['network'], '--network-alias', 'halodb', '--cpus', '0.5', '--memory', str(1024 ** 3),
           '--memory-swap', str(1024 ** 3), '--env-file', str(PRIVATE / 'mysql.env'),
           '-v', p['databaseVolume'] + ':/var/lib/mysql', p['mysqlImage'], *MYSQL_ARGS)
    start_halo(p)
    health()
    ready(Client(read(CREDENTIALS)['admin']))
    print('PASS independent cold clone; source volumes retained:', run_id, flush=True)


def install():
    p, _ = target()
    assert p['stage'] == 'started'
    ordinary = ROOT / 'build/libs' / f'qsl-management-{VERSION}.jar'
    jar = ordinary.with_name(ordinary.stem + '-halo-test.jar')
    original = ROOT / '.tmp/m702-source-ordinary.jar'
    assert hashlib.sha256(original.read_bytes()).hexdigest() == p['artifactSha256']
    with zipfile.ZipFile(original) as a, zipfile.ZipFile(ordinary) as b:
        assert set(a.namelist()) == set(b.namelist())
        assert all(a.read(n) == b.read(n) for n in a.namelist()), 'product archive content changed'
    with zipfile.ZipFile(ordinary) as a, zipfile.ZipFile(jar) as b:
        assert not any('M7TimedQsoOperations' in n for n in a.namelist())
        for name in ('audit/AuditWriter', 'qso/QsoOperations', 'qso/QsoService'):
            path = 'com/bi1kbu/qsl/' + name + '.class'
            assert a.read(path) == b.read(path)
    raw = jar.read_bytes()
    boundary = 'm702-hotspot-' + secrets.token_hex(16)
    body = (f'--{boundary}\r\nContent-Disposition: form-data; name="source"\r\n\r\nFILE\r\n'
            f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{jar.name}"\r\n'
            'Content-Type: application/java-archive\r\n\r\n').encode('utf-8')
    body += raw + f'\r\n--{boundary}--\r\n'.encode('ascii')
    admin = Client(read(CREDENTIALS)['admin'])
    admin.call('POST', CONSOLE + '/plugins/qsl-management/upgrade', body, expected=(200, 201),
               media='multipart/form-data; boundary=' + boundary)
    docker('restart', '-t', '30', p['container'])
    health()
    ready(Client(read(CREDENTIALS)['admin']))
    p.update(stage='hotspot-probe', artifactSha256=hashlib.sha256(raw).hexdigest())
    write(POINTER, p)
    writers.prepare()
    docker('stop', '-t', '60', p['container'])
    docker('restart', '-t', '60', p['databaseContainer'])
    database_ready(p)
    docker('start', p['container'])
    health()
    ready(Client(read(CREDENTIALS)['admin']))
    print('PASS timing probe installed, operators prepared, both services cold restarted', flush=True)


def capture():
    p, _ = target()
    assert p['stage'] == 'hotspot-probe'
    admin = Client(read(CREDENTIALS)['admin'])
    assert admin.call('GET', PROBE + '/result')['state'] == 'IDLE'
    assert Client(read(CREDENTIALS)['owner']).raw('POST', PROBE + '/start', {})[0] == 403
    assert Client(read(CREDENTIALS)['reader']).raw('GET', PROBE + '/result')[0] == 403
    start = admin.call('POST', PROBE + '/start', {}, expected=(202,))
    assert admin.raw('POST', PROBE + '/start', {})[0] == 409
    write(PRIVATE / 'hotspot-start.json', start)
    writers.run(False, False)
    finished_writers = datetime.now(timezone.utc).isoformat()
    deadline = time.monotonic() + 210
    while time.monotonic() < deadline:
        value = admin.call('GET', PROBE + '/result')
        write(PRIVATE / 'hotspot-result.json', value)
        if value['state'] in ('COMPLETED', 'FAILED'):
            break
        time.sleep(5)
    else:
        raise TimeoutError('bounded sampler failed to end')
    assert value['state'] == 'COMPLETED' and all(s['elapsedSeconds'] < 180 for s in value['samples'])
    assert len(value['qsoTimings']) >= 100 and all(t['signal'] == 'ON_COMPLETE' for t in value['qsoTimings'])
    time.sleep(5)
    assert admin.call('GET', PROBE + '/result') == value
    write(PRIVATE / 'hotspot-checks.json', {'runId': p['runId'], 'passed': True, 'diagnosticOnly': True,
          'writersFinishedAt': finished_writers, 'sampleCount': len(value['samples']), 'qsoTimingCount': len(value['qsoTimings']),
          'ordinaryCoreClassBytesUnchanged': True, 'samplingStopped': True, 'privilegeChecksPassed': True})
    print('PASS bounded writer CPU/queue capture:', len(value['samples']), len(value['qsoTimings']), flush=True)


def restore():
    p, _ = target()
    assert read(PRIVATE / 'hotspot-checks.json')['passed']
    for name in (p['container'], p['databaseContainer']):
        docker('stop', '-t', '60', name)
    source = read(SOURCE / 'environment.json')
    docker('start', source['databaseContainer'])
    database_ready(source)
    docker('start', source['container'])
    health()
    # Source image/ordinary hash were verified before cloning; verify its current-boot plugin explicitly.
    admin = Client(read(CREDENTIALS)['admin'])
    boot = json.loads(docker('inspect', source['container']))[0]['State']['StartedAt']
    for _ in range(90):
        plugin = admin.call('GET', '/apis/plugin.halo.run/v1alpha1/plugins/qsl-management')
        if plugin['spec']['version'] == VERSION and plugin.get('status', {}).get('phase') == 'STARTED' and plugin['status'].get('lastStartTime') and datetime.fromisoformat(plugin['status']['lastStartTime'].replace('Z', '+00:00')) >= datetime.fromisoformat(boot.replace('Z', '+00:00')):
            break
        time.sleep(1)
    else:
        raise TimeoutError('ordinary source did not restart')
    assert admin.raw('GET', PROBE + '/result')[0] == 404
    write(PRIVATE / 'source-restored.json', {'sourceRunId': source['runId'], 'cloneRunId': p['runId'],
          'ordinaryProbeUnavailable': True, 'diagnosticVolumesRetained': True})
    print('PASS ordinary completed fixture restored to 8093; diagnostic clone retained stopped', flush=True)


if __name__ == '__main__':
    assert os.environ.get('QSL_M702_PROFILE') == 'mysql-hotspots'
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=['clone', 'install', 'capture', 'restore'])
    {'clone': clone, 'install': install, 'capture': capture, 'restore': restore}[parser.parse_args().mode]()
