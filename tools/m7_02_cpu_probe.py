"""Bounded diagnostic sampling on the isolated MySQL CPU fixture, not performance acceptance."""

import argparse
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import hashlib
import os
import secrets
import time
import zipfile

assert os.environ.get('QSL_M702_PROFILE') == 'mysql-cpu', 'CPU fixture only'
from m7_02_env import (CONSOLE, CREDENTIALS, POINTER, PRIVATE, ROOT, VERSION,
                      Client, docker, health, read, ready, target, write)
from m7_02_measure import prepare, tier, verify

PROBE = '/apis/console.api.qslm702cpu.halo.run/v1alpha1'


def install():
    p, _ = target()
    assert p['stage'] == 'ready', 'fresh diagnostic fixture required'
    ordinary = ROOT / 'build/libs' / f'qsl-management-{VERSION}.jar'
    jar = ordinary.with_name(ordinary.stem + '-halo-test.jar')
    with zipfile.ZipFile(ordinary) as archive:
        assert not any('ProbeEndpoint' in name for name in archive.namelist())
        writer = archive.read('com/bi1kbu/qsl/audit/AuditWriter.class')
    with zipfile.ZipFile(ROOT / 'build/libs/qsl-management-3.0.0-m7.2.0.jar') as archive:
        assert writer == archive.read('com/bi1kbu/qsl/audit/AuditWriter.class'), 'keep original 256 writer'
    with zipfile.ZipFile(jar) as archive:
        assert 'com/bi1kbu/qsl/audit/M7CpuProbeEndpoint.class' in archive.namelist()
    raw = jar.read_bytes()
    boundary = 'm702cpu-' + secrets.token_hex(16)
    body = (f'--{boundary}\r\nContent-Disposition: form-data; name="source"\r\n\r\nFILE\r\n'
            f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{jar.name}"\r\n'
            'Content-Type: application/java-archive\r\n\r\n').encode('utf-8')
    body += raw + f'\r\n--{boundary}--\r\n'.encode('ascii')
    admin = Client(read(CREDENTIALS)['admin'])
    admin.call('POST', CONSOLE + '/plugins/qsl-management/upgrade', body, expected=(200, 201),
               media='multipart/form-data; boundary=' + boundary)
    docker('restart', '-t', '30', p['container'])
    health()
    admin = Client(read(CREDENTIALS)['admin'])
    ready(admin)
    assert admin.call('GET', PROBE + '/result')['state'] == 'IDLE'
    p.update(stage='cpu-probe', artifactSha256=hashlib.sha256(raw).hexdigest())
    write(POINTER, p)
    print('PASS CPU probe installed; original 256 writer byte-equivalent', flush=True)


def warm():
    assert target()[0]['stage'] == 'cpu-probe'
    prepare()
    tier(1000, 0)
    verify(1000, True)
    print('PASS diagnostic 1000 fixture and cold restart', flush=True)


def capture():
    p, _ = target()
    assert p['stage'] == 'cpu-probe'
    credentials = read(CREDENTIALS)
    admin = Client(credentials['admin'])
    checks = {}
    for role in ('owner', 'reader'):
        client = Client(credentials[role])
        checks[role + 'ResultDenied'] = client.raw('GET', PROBE + '/result')[0] == 403
        checks[role + 'StartDenied'] = client.raw('POST', PROBE + '/start', {})[0] == 403
    assert all(checks.values())
    assert admin.call('GET', PROBE + '/result')['state'] == 'IDLE'
    stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')
    directory = PRIVATE / ('cpu-' + stamp)
    directory.mkdir()
    started = admin.call('POST', PROBE + '/start', {}, expected=(202,))
    checks['repeatStartConflict'] = admin.raw('POST', PROBE + '/start', {})[0] == 409
    write(directory / 'start.json', started)
    with ThreadPoolExecutor(max_workers=1) as pool:
        workload = pool.submit(tier, 5000, 5)
        deadline = time.monotonic() + 210
        while time.monotonic() < deadline:
            value = admin.call('GET', PROBE + '/result')
            write(directory / 'result.json', value)
            if value['state'] in ('COMPLETED', 'FAILED'):
                break
            time.sleep(5)
        else:
            raise TimeoutError('bounded CPU probe did not finish')
        assert value['state'] == 'COMPLETED', 'probe failure saved privately'
        assert value['maximumWindowSeconds'] == 180 and all(s['elapsedSeconds'] < 180 for s in value['samples'])
        time.sleep(5)
        checks['samplingStopped'] = admin.call('GET', PROBE + '/result') == value
        write(directory / 'checks.json', {'runId': p['runId'], 'checks': checks,
                                         'diagnosticOnly': True, 'sampleCount': len(value['samples'])})
        assert all(checks.values())
        print('PASS bounded CPU capture:', len(value['samples']), 'samples', flush=True)
        if not workload.done():
            write(PRIVATE / 'diagnostic-stop.json', {'runId': p['runId'], 'samplingCompleted': True,
                  'reason': 'Bounded sample completed; stop remaining synthetic load and retain partial task.'})
            docker('stop', '-t', '60', p['container'])
            try:
                workload.result()
            except Exception as error:
                # Intentional service stop interrupts the diagnostic HTTP workload; never count it as a timing pass.
                write(directory / 'workload-interruption.json', {'intentionalStop': True, 'errorType': type(error).__name__})
        else:
            workload.result()
    print('PASS diagnostic sampling finished; raw sample:', str(directory / 'result.json'), flush=True)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=['install', 'warm', 'capture'])
    {'install': install, 'warm': warm, 'capture': capture}[parser.parse_args().mode]()
