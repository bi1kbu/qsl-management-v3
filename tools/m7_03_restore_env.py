"""Switch the isolated 8094 M7-03 source and a fresh MySQL restore target.

The original .dev/m7-03 files remain the source profile. The restore profile and
switch manifest live under .dev/m7-03/.profiles. No volume is removed or copied.
"""

import argparse
from datetime import datetime, timezone
from pathlib import Path
import secrets
import socket
import time

from m0_recovery import DATABASE_ARGUMENTS

import m7_03_env as env

ROOT = env.PRIVATE
PROFILES = ROOT / '.profiles'
MANIFEST = PROFILES / 'manifest.json'
SOURCE = ROOT
RESTORE = PROFILES / 'target'
H2 = PROFILES / 'h2'
MYSQL_TARGET = env.target
MYSQL_READY = env.database_ready


def configure(directory):
    env.PRIVATE = directory
    env.POINTER = directory / 'environment.json'
    env.CREDENTIALS = directory / 'credentials.json'
    env.target = h2_target if directory == H2 else MYSQL_TARGET
    env.database_ready = (lambda p: None) if directory == H2 else MYSQL_READY


def profile(name):
    return {'source': SOURCE, 'target': RESTORE, 'h2': H2}[name]


def validate_profile(directory, running):
    """Validate all identities and resources, including stopped containers."""
    p = env.read(directory / 'environment.json')
    if directory == H2:
        validate_h2_identity(p)
        env.validate_network(p)
        db = None
    else:
        env.validate_identity(p)
        db = env.database(p)
    env.validate_volume(p['volume'], p['runId'])
    halo = env.validate_container(p, p['container'], env.IMAGE, 1_500_000_000,
        (p['volume'], '/root/.halo2'),
        {'8090/tcp': [{'HostIp': '127.0.0.1', 'HostPort': '8094'}]})
    values = halo['Config']['Env']
    assert 'JVM_OPTS=' + env.JVM_OPTS in values
    assert halo['Config']['Entrypoint'] == ['sh']
    command = ['-c', env.JAVA_ENTRYPOINT, '--halo.external-url=http://localhost:8094']
    if directory == H2:
        assert halo['Config']['Cmd'] == command + DATABASE_ARGUMENTS
        assert not any(v.startswith(('SPRING_R2DBC_', 'SPRING_SQL_INIT_PLATFORM=')) for v in values)
    else:
        assert 'SPRING_R2DBC_URL=r2dbc:pool:mysql://halodb:3306/halo' in values
        assert 'SPRING_SQL_INIT_PLATFORM=mysql' in values
        assert halo['Config']['Cmd'] == command
        assert db['State']['Running'] == running
    assert halo['State']['Running'] == running
    assert (directory / 'credentials.json').is_file(), 'profile credentials missing'
    return p



def validate_h2_identity(p):
    import re
    run_id = p['runId']
    assert re.fullmatch(r'\d{8}t\d{6}z-[0-9a-f]{8}', run_id)
    name = 'qsl-m7-03-' + run_id
    assert p['base'] == env.BASE and p['engine'] == 'h2'
    assert p['container'] == p['volume'] == name and p['network'] == name + '-network'
    assert not any(k in p for k in ('databaseContainer', 'databaseVolume', 'mysqlImage'))


def h2_target():
    p = validate_profile(H2, True)
    return p, env.inspect('inspect', p['container'])


def create_h2():
    H2.mkdir(parents=True, exist_ok=False)
    run_id = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ').lower() + '-' + secrets.token_hex(4)
    name = 'qsl-m7-03-' + run_id
    p = {'base': env.BASE, 'engine': 'h2', 'runId': run_id, 'container': name,
         'volume': name, 'network': name + '-network'}
    validate_h2_identity(p)
    assert name not in env.docker('ps', '-a', '--format', '{{.Names}}').splitlines()
    assert name not in env.docker('volume', 'ls', '--format', '{{.Name}}').splitlines()
    assert p['network'] not in env.docker('network', 'ls', '--format', '{{.Name}}').splitlines()
    env.write(H2 / 'environment.json', p)
    # Credentials are generated before startup so the same identity survives interrupted setup.
    env.write(H2 / 'credentials.json', {'admin': {'name': 'm703-h2-admin',
        'password': 'M703!' + secrets.token_hex(20)}})
    env.docker('network', 'create', '--label', env.LABEL + '=' + run_id, p['network'])
    env.validate_network(p)
    env.docker('volume', 'create', '--label', env.LABEL + '=' + run_id, name)
    env.validate_volume(name, run_id)
    port_free()
    env.docker('run', '-d', '--name', name, '--label', env.LABEL + '=' + run_id,
        '--network', p['network'], '--cpus', '1.5', '--memory', str(env.MEMORY),
        '--memory-swap', str(env.MEMORY), '-p', '127.0.0.1:8094:8090',
        '-e', 'JVM_OPTS=' + env.JVM_OPTS, '-v', name + ':/root/.halo2',
        '--entrypoint', 'sh', env.IMAGE, '-c', env.JAVA_ENTRYPOINT,
        '--halo.external-url=http://localhost:8094', *DATABASE_ARGUMENTS)
    configure(H2)
    # Reuse the native setup and login flow with the H2 target validator.
    env.setup()

def load_manifest():
    manifest = env.read(MANIFEST)
    assert manifest['active'] in ('source', 'target', 'h2', 'none')
    assert set(manifest['runs']) <= {'source', 'target', 'h2'} and 'source' in manifest['runs']
    return manifest


def check_run(manifest, name, p):
    assert manifest['runs'][name] == p['runId'], 'profile run ID differs from manifest'


def initialize():
    if MANIFEST.exists():
        return load_manifest()
    p = validate_profile(SOURCE, True)
    PROFILES.mkdir(parents=True, exist_ok=True)
    manifest = {'active': 'source', 'runs': {'source': p['runId']}}
    env.write(MANIFEST, manifest)
    return manifest


def port_free():
    with socket.socket() as probe:
        assert probe.connect_ex(('127.0.0.1', 8094)) != 0, '8094 occupied after stopping the validated Halo'


def stop_profile(manifest, name):
    assert manifest['active'] == name
    p = validate_profile(profile(name), True)
    check_run(manifest, name, p)
    env.docker('stop', '-t', '30', p['container'])
    if name != 'h2':
        # Revalidate the database and stopped Halo before touching MySQL.
        db = env.database(p)
        assert db['State']['Running']
        halo = env.validate_container(p, p['container'], env.IMAGE, 1_500_000_000,
            (p['volume'], '/root/.halo2'), {'8090/tcp': [{'HostIp': '127.0.0.1', 'HostPort': '8094'}]})
        assert not halo['State']['Running']
        env.docker('stop', '-t', '60', p['databaseContainer'])
    validate_profile(profile(name), False)
    manifest['active'] = 'none'
    env.write(MANIFEST, manifest)
    port_free()


def start_profile(manifest, name):
    assert manifest['active'] == 'none'
    p = validate_profile(profile(name), False)
    check_run(manifest, name, p)
    port_free()
    if name != 'h2':
        env.docker('start', p['databaseContainer'])
        MYSQL_READY(p)
    # Recheck the Halo identity while the DB starts and before binding 8094.
    halo = env.validate_container(p, p['container'], env.IMAGE, 1_500_000_000,
        (p['volume'], '/root/.halo2'), {'8090/tcp': [{'HostIp': '127.0.0.1', 'HostPort': '8094'}]})
    assert not halo['State']['Running']
    port_free()
    env.docker('start', p['container'])
    validate_profile(profile(name), True)
    manifest['active'] = name
    env.write(MANIFEST, manifest)
    configure(profile(name))
    env.health()
    if p.get('version'):
        env.ready(env.Client(env.read(env.CREDENTIALS)['admin']), p['version'])
    print('PASS active profile:', name, p['runId'])


def switch(name):
    manifest = initialize()
    current = manifest['active']
    if current == name:
        p = validate_profile(profile(name), True)
        check_run(manifest, name, p)
        print('PASS already active:', name, p['runId'])
        return
    # Validate every registered profile before stopping anything.
    for registered in manifest['runs']:
        observed = validate_profile(profile(registered), registered == current)
        check_run(manifest, registered, observed)
    # Before stopping anything, ensure an existing destination is exactly the recorded stopped profile.
    if name in manifest['runs']:
        p = validate_profile(profile(name), False)
        check_run(manifest, name, p)
    else:
        assert name in ('target', 'h2') and not profile(name).exists(), 'unregistered target profile; investigate manually'
    if current != 'none':
        stop_profile(manifest, current)
    if name not in manifest['runs']:
        port_free()
        if name == 'h2':
            create_h2()
        else:
            configure(RESTORE)
            env.setup()
        p = validate_profile(profile(name), True)
        assert p['runId'] not in manifest['runs'].values()
        manifest['runs'][name] = p['runId']
        manifest['active'] = name
        env.write(MANIFEST, manifest)
        print('PASS fresh target active:', name, p['runId'])
    else:
        start_profile(manifest, name)


def active():
    manifest = load_manifest()
    name = manifest['active']
    assert name != 'none', 'no active profile; investigate any interrupted switch'
    p = validate_profile(profile(name), True)
    check_run(manifest, name, p)
    configure(profile(name))
    return name, p



def maintenance_ready(admin, version, previous=None):
    """Verify plugin startup and the same paused restore, without requiring open business routes."""
    name, p = active()
    assert name in ('target', 'h2')
    saved = env.read(SOURCE / 'backup-verification' / ('restore-' + name + '.json'))
    job_id = saved['job']['id']
    _, info = env.target()
    boot = datetime.fromisoformat(info['State']['StartedAt'].replace('Z', '+00:00'))
    for _ in range(120):
        status, plugin = admin.raw('GET', env.PLUGIN)
        if status == 200:
            started = plugin.get('status', {}).get('lastStartTime')
            if (plugin['spec']['version'] == version and plugin['spec']['enabled']
                    and plugin.get('status', {}).get('phase') == 'STARTED' and started
                    and started != previous and datetime.fromisoformat(started.replace('Z', '+00:00')) >= boot):
                overview_status, overview = admin.raw('GET', env.API + '/backups')
                detail_status, detail = admin.raw('GET', env.API + '/backups/' + job_id)
                business_status, _ = admin.raw('GET', env.API + '/instances')
                if (overview_status == 200 and overview['maintaining'] is True and detail_status == 200
                        and detail['job']['id'] == job_id and detail['job']['state'] == 'PAUSED'
                        and business_status == 503):
                    return
        time.sleep(1)
    raise TimeoutError('plugin startup or paused restore maintenance state not ready')

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=['switch-source', 'switch-target', 'switch-h2', 'target', 'readiness', 'install'])
    parser.add_argument('jar', nargs='?')
    parser.add_argument('--expect-maintenance', action='store_true',
                        help='install while the recorded restore is paused in maintenance')
    args = parser.parse_args()
    if args.expect_maintenance and args.mode != 'install':
        parser.error('--expect-maintenance is only valid for install')
    if (args.mode == 'install') != bool(args.jar):
        parser.error('install requires exactly one jar; other modes accept no jar')
    if args.mode.startswith('switch-'):
        switch(args.mode.removeprefix('switch-'))
        return
    name, p = active()
    if args.mode == 'target':
        print('PASS active profile:', name, p['runId'])
    elif args.mode == 'readiness':
        env.database_ready(p)
        env.health()
        env.ready(env.Client(env.read(env.CREDENTIALS)['admin']), p['version'])
        print('PASS active profile ready:', name, p['runId'])
    else:
        if args.expect_maintenance:
            assert name in ('target', 'h2')
            maintenance_ready(env.Client(env.read(env.CREDENTIALS)['admin']), p['version'])
            env.ready = maintenance_ready
        env.install(args.jar)


if __name__ == '__main__':
    main()
