"""Only the pointer-bound 8092 recovery copy may be changed by this verifier."""

import argparse
from contextlib import redirect_stdout
from datetime import datetime, timezone
import hashlib
import io
import json
from pathlib import Path
import re
import time

import m0_recovery as cold
import m6_01_smoke
from m6_03_smoke import Fixture
from m0_smoke import CONSOLE, request
from m6_05_recovery import (API, BASE, DIRECTORY, POINTER, ROOT, SEED, SNAPSHOT, TARGET,
                           actors, call, key, read, verify, wait_task, write)

PLUGIN = '/apis/plugin.halo.run/v1alpha1/plugins/qsl-management'


def target():
    p = read(POINTER)
    assert p['stage'] == 'restored' and p['base'] == TARGET
    assert p['container'].startswith('qsl-m6-05-') and p['volume'] == p['container']
    assert p['container'] != cold.SOURCE and p['volume'] != cold.SOURCE_VOLUME
    info = json.loads(cold.docker('inspect', p['container']))[0]
    assert info['Config']['Image'] == cold.IMAGE
    assert info['HostConfig']['PortBindings'] == {'8090/tcp': [{'HostIp': '127.0.0.1', 'HostPort': '8092'}]}
    assert [m['Name'] for m in info['Mounts'] if m['Destination'] == '/root/.halo2'] == [p['volume']]
    return p


def evidence(label, values):
    assert re.fullmatch('[a-z0-9-]+', label)
    stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')
    write(ROOT / 'docs/delivery/evidence' / f'm6-05-{label}-{stamp}.json', values, exclusive=True)


def replay(base, version, label):
    if base == TARGET:
        wait_plugin(True, version)
    verify(base)
    f = Fixture('readback', 'm603-verified2')
    f.read_base = base
    # The old verifier predates a selectable origin; redirect only its HTTP
    # adapter in this process. Its immutable original fixture is never edited.
    m6_01_smoke.request = lambda *args, **kwargs: request(*args, **kwargs, base=base)
    with redirect_stdout(io.StringIO()):
        f.readback(version)
    assert all(check['passed'] for check in f.checks)
    evidence(label, {'passed': True, 'base': base, 'version': version, 'controlledResponses': len(read(SNAPSHOT)['values']),
                     'attachmentHashes': len(read(SNAPSHOT)['attachments']), 'm603Checks': len(f.checks), 'checks': f.checks})
    print('PASS recovery replay:', label, len(f.checks), flush=True)


def wait_plugin(enabled, version=None, absent=False):
    admin, _ = actors()
    boot = json.loads(cold.docker('inspect', target()['container']))[0]['State']['StartedAt']
    boot = datetime.fromisoformat(boot.replace('Z', '+00:00'))
    deadline = time.monotonic() + 55
    while time.monotonic() < deadline:
        status, plugin = request('GET', PLUGIN, user=admin, base=TARGET)
        if absent and status == 404:
            return
        if not absent and status == 200:
            phase = plugin.get('status', {}).get('phase')
            if plugin['spec'].get('enabled') == enabled and (
                    (enabled and phase == 'STARTED') or (not enabled and phase == 'DISABLED')) and (
                    version is None or plugin['spec']['version'] == version):
                if enabled:
                    # Halo persists STARTED across process shutdown. Its global
                    # health check may be ready before this plugin starts again.
                    started = plugin.get('status', {}).get('lastStartTime')
                    if not started or datetime.fromisoformat(started.replace('Z', '+00:00')) < boot:
                        time.sleep(0.5)
                        continue
                    route_status, _ = request('GET', API + '/instances/' + read(SEED)['callsignId'],
                                              user=admin, base=TARGET)
                    if route_status != 200:
                        time.sleep(0.5)
                        continue
                return
        time.sleep(0.5)
    raise TimeoutError('native plugin state did not converge in 55 seconds')


def state(enabled):
    target()
    admin, _ = actors()
    call('PUT', CONSOLE + '/plugins/qsl-management/plugin-state', admin, {'enable': enabled}, base=TARGET)
    wait_plugin(enabled)
    print('PASS recovery plugin', 'enabled' if enabled else 'disabled', flush=True)


def restart():
    p = target()
    cold.docker('restart', '-t', '30', p['container'])
    cold.ready(TARGET)
    status, plugin = request('GET', PLUGIN, user=actors()[0], base=TARGET)
    if status == 200:
        wait_plugin(plugin['spec']['enabled'], plugin['spec']['version'])
    else:
        assert status == 404


def checkpoint(label):
    assert re.fullmatch('[a-z0-9-]+', label)
    p = target()
    path = DIRECTORY / 'checkpoints' / (label + '.tar.gz')
    assert not path.exists()
    path.parent.mkdir(parents=True, exist_ok=True)
    cold.docker('stop', '-t', '30', p['container'])
    try:
        status = json.loads(cold.docker('inspect', p['container']))[0]['State']
        assert not status['Running'] and not status['OOMKilled'] and status['ExitCode'] in (0, 143)
        raw = cold.docker('run', '--rm', '--network', 'none', '--entrypoint', 'tar',
                          '--mount', f"type=volume,source={p['volume']},target=/source,readonly", cold.IMAGE,
                          '-czf', '-', '-C', '/source', '.', binary=True)
        with path.open('xb') as handle:
            handle.write(raw)
    finally:
        cold.docker('start', p['container'])
        cold.ready(TARGET)
    print('PASS recovery-only cold checkpoint:', label, hashlib.sha256(raw).hexdigest(), flush=True)


def upload(jar, install=False):
    target()
    admin, _ = actors()
    jar = Path(jar).resolve()
    assert jar.parent == (ROOT / 'build/libs').resolve() and jar.name == 'qsl-management-3.0.0-m6.5.0.jar'
    boundary = 'm605-' + key()
    payload = (f'--{boundary}\r\nContent-Disposition: form-data; name="source"\r\n\r\nFILE\r\n'
               f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{jar.name}"\r\n'
               'Content-Type: application/java-archive\r\n\r\n').encode() + jar.read_bytes() + f'\r\n--{boundary}--\r\n'.encode()
    action = '/plugins/install' if install else '/plugins/qsl-management/upgrade'
    call('POST', CONSOLE + action, admin, payload, base=TARGET, statuses=(200, 201),
         content_type='multipart/form-data; boundary=' + boundary)
    plugin = call('GET', PLUGIN, admin, base=TARGET)
    assert plugin['spec']['version'] == '3.0.0-m6.5.0'
    if not plugin['spec'].get('enabled'):
        call('PUT', CONSOLE + '/plugins/qsl-management/plugin-state', admin, {'enable': True}, base=TARGET)
    # Existing project deployments use a whole-Halo restart to rebuild native
    # plugin routes/indices after hot installation, rather than retrying writes.
    restart()
    wait_plugin(True, '3.0.0-m6.5.0')
    print('PASS recovery plugin', 'reinstalled' if install else 'upgraded', hashlib.sha256(jar.read_bytes()).hexdigest(), flush=True)


def uninstall():
    target()
    state(False)
    admin, _ = actors()
    call('DELETE', PLUGIN, admin, base=TARGET, statuses=(200, 202))
    wait_plugin(False, absent=True)
    print('PASS native uninstall on recovery copy', flush=True)


def continuation():
    target()
    wait_plugin(True, '3.0.0-m6.5.0')
    assert not (DIRECTORY / 'continuation.json').exists()
    admin, owner = actors()
    f = read(SEED)
    scope = API + '/instances/' + f['callsignId']
    path = scope + '/card-builds/' + f['pausedBuild']
    before = call('GET', path, owner, base=TARGET)
    assert before['state'] == 'PAUSED'
    stock = before['currentStock']
    call('POST', path + '/continue', owner, {'version': before['version'],
         'designVersion': stock['design']['version'], 'batchVersion': stock['batch']['version']}, base=TARGET)
    after = wait_task(path, owner, base=TARGET)
    items = call('GET', path + '/items?page=1&size=100', owner, base=TARGET)
    assert len(items['items']) == 1 and items['items'][0]['state'] == 'CREATED'
    command = {'requestId': key(), 'fields': {'kind': 'OTHER', 'receivedDate': '2026-11-01',
               'name': '恢复副本继续编号', 'note': '只在8092建立'}, 'images': []}
    issued = call('POST', scope + '/received-items', owner, command, base=TARGET, statuses=(200, 201))
    retried = call('POST', scope + '/received-items', owner, command, base=TARGET, statuses=(200, 201))
    assert issued['number'] == 'R-000003' and issued['id'] == retried['id'] and issued['number'] == retried['number']
    batch = call('GET', scope + '/cardbatches/' + f['batchId'], owner, base=TARGET)
    assert batch['occupied'] == 2 and batch['available'] == 8
    write(DIRECTORY / 'continuation.json', {'task': after, 'items': items, 'received': issued,
          'request': command, 'batch': batch}, exclusive=True)
    # Native attachment guards must still protect even historical references.
    names = [name for name in f['attachments'] if not name.startswith('import-')]
    for name in names:
        denial = call('DELETE', '/apis/storage.halo.run/v1alpha1/attachments/' + name, admin, base=TARGET, statuses=(403,))
        assert '曾被卡款或卡片引用' in denial.get('detail', denial.get('message', ''))
    evidence('continuation', {'passed': True, 'base': TARGET, 'pausedTaskManuallyCompleted': True,
              'newCardCount': 1, 'occupied': 2, 'available': 8, 'previousHighestDeleted': f['highestNumber'],
              'nextNumber': issued['number'], 'requestReplaySameRecord': True, 'protectedImageCount': len(names)})
    print('PASS recovery manual continuation, inventory, numbering, idempotence and image protection', flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=['replay', 'disable', 'enable', 'checkpoint', 'upgrade', 'uninstall', 'install', 'continue', 'restart'])
    parser.add_argument('--base', choices=[BASE, TARGET], default=TARGET)
    parser.add_argument('--version', default='3.0.0-m6.4.3')
    parser.add_argument('--label', default='restored')
    args = parser.parse_args()
    if args.mode == 'replay':
        replay(args.base, args.version, args.label)
    elif args.mode in ('disable', 'enable'):
        state(args.mode == 'enable')
    elif args.mode == 'checkpoint':
        checkpoint(args.label)
    elif args.mode in ('install', 'upgrade'):
        upload(ROOT / 'build/libs/qsl-management-3.0.0-m6.5.0.jar', args.mode == 'install')
    elif args.mode == 'uninstall':
        uninstall()
    elif args.mode == 'restart':
        restart()
    else:
        continuation()


if __name__ == '__main__':
    main()
