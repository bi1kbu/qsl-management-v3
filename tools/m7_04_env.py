"""Create and rotate preserved M7-04 MySQL profiles on localhost:8095 only.

All resources are recorded before creation. No container, volume or network is
deleted. Existing M7-03 profiles and their environment guards are not modified.
"""

import argparse
from datetime import datetime, timezone
import hashlib
import http.cookiejar
import json
import os
from pathlib import Path
import re
import secrets
import socket
import time
import urllib.error
import urllib.parse
import urllib.request
import zipfile

from m0_recovery import IMAGE, JAVA_ENTRYPOINT, docker
from m0_smoke import API, CONSOLE, ROOT, NoRedirect
from m7_03_env import Client as NativeClient, MYSQL_IMAGE, MYSQL_ARGS, artifact

BASE = 'http://127.0.0.1:8095'
EXTERNAL = 'http://localhost:8095'
RUNSET = os.environ.get('QSL_M704_RUNSET', 'initial')
assert RUNSET in ('initial', 'business-revisions'), 'unknown M7-04 run set'
PRIVATE = ROOT / ('.dev/m7-04' if RUNSET == 'initial' else '.dev/m7-04-revisions')
MANIFEST = PRIVATE / 'manifest.json'
PROFILES = ('source', 'target', 'native')
LABEL = 'qsl.m7-04'
MEMORY = 1024 ** 3
JVM_OPTS = '-Xms256m -Xmx512m'
PLUGIN = '/apis/plugin.halo.run/v1alpha1/plugins/qsl-management'
PROBE_VERSION = '3.0.0-m7.4.0' if RUNSET == 'initial' else '3.0.0-m7.4.2'


def write(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + '\n',
                    encoding='utf-8', newline='\n')


def read(path):
    return json.loads(path.read_text(encoding='utf-8'))


def directory(name):
    assert name in PROFILES, 'unknown M7-04 profile'
    return PRIVATE / name


def manifest():
    value = read(MANIFEST)
    assert value['base'] == BASE and value['active'] in (*PROFILES, None)
    assert set(value['profiles']) <= set(PROFILES)
    assert value['active'] is None or value['active'] in value['profiles']
    assert len(set(value['profiles'].values())) == len(value['profiles'])
    return value


def identity(p, name):
    run_id = p['runId']
    assert name in PROFILES and p['profile'] == name and p['base'] == BASE
    assert re.fullmatch(r'\d{8}t\d{6}z-[0-9a-f]{8}', run_id)
    stem = 'qsl-m7-04-' + name + '-' + run_id
    assert p['container'] == p['volume'] == stem
    assert p['databaseContainer'] == p['databaseVolume'] == stem + '-mysql'
    assert p['network'] == stem + '-network'
    assert p['haloImage'] == IMAGE and p['mysqlImage'] == MYSQL_IMAGE
    assert p['state'] in ('CREATING', 'READY')


def pointer(name):
    value = manifest()
    p = read(directory(name) / 'environment.json')
    identity(p, name)
    assert value['profiles'][name] == p['runId'], 'profile differs from M7-04 manifest'
    return p


def inspect(*args):
    return json.loads(docker(*args))[0]


def labels(p):
    return {LABEL: p['runId'], LABEL + '.profile': p['profile']}


def require_labels(p, observed):
    assert all((observed or {}).get(key) == value for key, value in labels(p).items())


def label_args(p):
    return [part for key, value in labels(p).items() for part in ('--label', key + '=' + value)]


def volume(p, name):
    assert name in (p['volume'], p['databaseVolume'])
    item = inspect('volume', 'inspect', name)
    assert item['Name'] == name
    require_labels(p, item.get('Labels'))


def network(p):
    item = inspect('network', 'inspect', p['network'])
    assert item['Name'] == p['network'] and not item['Internal']
    require_labels(p, item.get('Labels'))
    assert {entry['Name'] for entry in (item.get('Containers') or {}).values()} <= {
        p['container'], p['databaseContainer']}, 'unrecorded container joined private network'


def environment_file(name, filename):
    result = {}
    for line in (directory(name) / filename).read_text(encoding='utf-8').splitlines():
        key, value = line.split('=', 1)
        assert key not in result
        result[key] = value
    return result


def container(p, database=False):
    name = p['databaseContainer'] if database else p['container']
    item = inspect('inspect', name)
    host, config = item['HostConfig'], item['Config']
    assert item['Name'] == '/' + name
    assert config['Image'] == (MYSQL_IMAGE if database else IMAGE)
    require_labels(p, config.get('Labels'))
    assert host['Memory'] == host['MemorySwap'] == MEMORY
    assert host['NanoCpus'] == (500_000_000 if database else 1_500_000_000)
    assert not host['Privileged']
    expected_ports = {} if database else {'8090/tcp': [{'HostIp': '127.0.0.1', 'HostPort': '8095'}]}
    assert (host['PortBindings'] or {}) == expected_ports
    assert len(item['Mounts']) == 1
    mount = item['Mounts'][0]
    assert mount['Type'] == 'volume' and mount['RW']
    assert (mount['Name'], mount['Destination']) == (
        (p['databaseVolume'], '/var/lib/mysql') if database else (p['volume'], '/root/.halo2'))
    assert set(item['NetworkSettings']['Networks']) == {p['network']}
    env = dict(value.split('=', 1) for value in config['Env'])
    expected = environment_file(p['profile'], 'mysql.env' if database else 'halo.env')
    assert all(env.get(key) == value for key, value in expected.items()), 'container environment differs'
    if database:
        assert config['Cmd'] == MYSQL_ARGS
        assert 'halodb' in item['NetworkSettings']['Networks'][p['network']]['Aliases']
    else:
        assert env.get('JVM_OPTS') == JVM_OPTS
        assert config['Entrypoint'] == ['sh']
        assert config['Cmd'] == ['-c', JAVA_ENTRYPOINT, '--halo.external-url=' + EXTERNAL]
    return item


def validate_profile(name, running):
    p = pointer(name)
    network(p)
    volume(p, p['volume'])
    volume(p, p['databaseVolume'])
    halo, db = container(p), container(p, True)
    assert halo['State']['Running'] == running and db['State']['Running'] == running
    assert (directory(name) / 'credentials.json').is_file()
    return p, halo


def validate_all():
    value = manifest()
    for name in value['profiles']:
        validate_profile(name, name == value['active'])
    return value


def active():
    name = manifest()['active']
    assert name is not None, 'no M7-04 profile is active'
    p, halo = validate_profile(name, True)
    return name, p, halo


def target():
    _, p, halo = active()
    return p, halo


def port_free():
    with socket.socket() as probe:
        assert probe.connect_ex(('127.0.0.1', 8095)) != 0, '8095 occupied; no unknown service will be stopped'


def database_ready(p):
    for _ in range(180):
        assert container(p, True)['State']['Running'], 'M7-04 MySQL stopped during startup'
        try:
            result = docker('exec', p['databaseContainer'], 'sh', '-c',
                'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql --user=halo --host=127.0.0.1 --protocol=tcp '
                '--batch --raw --skip-column-names halo -e "SELECT VERSION()"')
            assert result == '8.4.13', 'unexpected pinned MySQL server version'
            return
        except RuntimeError as error:
            if not any(code in str(error) for code in ('ERROR 2002 ', 'ERROR 2003 ')):
                raise
        time.sleep(1)
    raise TimeoutError('8095 MySQL readiness timed out')


class Client(NativeClient):
    """Reuse native cookie/CSRF login, with a separately guarded 8095 transport."""
    def __init__(self, user=None, profile=None):
        self.profile = profile or manifest()['active']
        assert self.profile is not None and manifest()['active'] == self.profile
        self.run_id = pointer(self.profile)['runId']
        validate_profile(self.profile, True)
        self.user = user
        self.jar = (http.cookiejar.LWPCookieJar(str(directory(self.profile) / (user['name'] + '.cookies')))
                    if user else http.cookiejar.CookieJar())
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.jar), NoRedirect())
        if user:
            self.login()

    def raw(self, method, path, data=None, media='application/json', timeout=120, accept='application/json'):
        value = manifest()
        assert value['active'] == self.profile and value['profiles'][self.profile] == self.run_id
        assert path.startswith('/') and not path.startswith('//')
        headers = {'Accept': accept, 'X-Requested-With': 'XMLHttpRequest'}
        if data is not None:
            headers['Content-Type'] = media
            if media == 'application/json':
                data = json.dumps(data, ensure_ascii=False).encode('utf-8')
            elif isinstance(data, str):
                data = data.encode('utf-8')
        request = urllib.request.Request(BASE + path, data=data, headers=headers, method=method)
        try:
            with self.opener.open(request, timeout=timeout) as response:
                status, body = response.status, response.read()
        except urllib.error.HTTPError as error:
            status, body = error.code, error.read()
        try:
            result = json.loads(body)
        except (ValueError, UnicodeDecodeError):
            result = body.decode('utf-8')
        return status, result


def client_for(name):
    validate_profile(name, True)
    return Client(read(directory(name) / 'credentials.json')['admin'], name)


def create_user(label, roles, profile=None):
    """Create a recorded test account once; never take over an unrecorded user."""
    name, _, _ = active()
    assert profile is None or profile == name
    assert label in ('owner', 'operator')
    expected_roles = ['qsl-management-callsign-admin'] if label == 'owner' else ['qsl-management-operator']
    assert roles == expected_roles
    credentials_path = directory(name) / 'credentials.json'
    credentials = read(credentials_path)
    username = 'm704-' + name + '-' + label
    admin = client_for(name)
    status, _ = admin.raw('GET', '/api/v1alpha1/users/' + username)
    assert status in (200, 404), 'cannot inspect dedicated M7-04 account'
    if label not in credentials:
        assert status == 404, 'unrecorded account already exists; refusing to take it over'
        credentials[label] = {'name': username, 'password': 'M704!' + secrets.token_hex(20)}
        write(credentials_path, credentials)
    user = credentials[label]
    assert user['name'] == username
    if status == 404:
        target()
        admin.call('POST', CONSOLE + '/users', {**user, 'displayName': username,
            'email': username + '@example.invalid', 'roles': roles}, expected=(200, 201))
    Client(user, name)
    account = admin.call('GET', '/api/v1alpha1/users/' + username)
    assert account['metadata']['creationTimestamp'] and not account.get('spec', {}).get('disabled', False)
    return user


def provision_users():
    name, p, _ = active()
    ready(client_for(name), p['version'])
    create_user('owner', ['qsl-management-callsign-admin'], name)
    create_user('operator', ['qsl-management-operator'], name)
    admin = client_for(name)
    credentials = read(directory(name) / 'credentials.json')
    accounts = {}
    bindings = admin.call('GET', '/api/v1alpha1/rolebindings?size=1000')
    assert len(bindings['items']) == bindings['total'], 'role-binding inspection was truncated'
    for label in ('admin', 'owner', 'operator'):
        user = credentials[label]
        account = admin.call('GET', '/api/v1alpha1/users/' + user['name'])
        roles = sorted({item['roleRef']['name'] for item in bindings['items']
            if any(subject.get('kind') == 'User' and subject.get('name') == user['name']
                   for subject in item.get('subjects', []))})
        expected = {'admin': ['super-role'], 'owner': ['qsl-management-callsign-admin'],
                    'operator': ['qsl-management-operator']}[label]
        assert roles == expected, 'dedicated account roles differ from the requested fixture'
        accounts[label] = {'username': user['name'], 'createdAt': account['metadata']['creationTimestamp'],
                           'roles': roles}
    write(directory(name) / 'account-identities.json', accounts)
    print('PASS 8095 three native accounts ready:', name, flush=True)
    return credentials


def health():
    client = Client()
    for _ in range(180):
        try:
            if client.raw('GET', '/actuator/health/readiness', timeout=3)[0] == 200:
                return
        except (urllib.error.URLError, TimeoutError, ConnectionError):
            pass
        time.sleep(1)
    raise TimeoutError('8095 Halo readiness timed out')


def ready(admin, version, previous=None):
    _, info = target()
    boot = datetime.fromisoformat(info['State']['StartedAt'].replace('Z', '+00:00'))
    for _ in range(120):
        status, plugin = admin.raw('GET', PLUGIN)
        if status == 200:
            started = plugin.get('status', {}).get('lastStartTime')
            if (plugin['spec']['version'] == version and plugin['spec']['enabled']
                    and plugin.get('status', {}).get('phase') == 'STARTED' and started
                    and started != previous and datetime.fromisoformat(started.replace('Z', '+00:00')) >= boot
                    and admin.raw('GET', API + '/instances')[0] == 200):
                return
        time.sleep(1)
    raise TimeoutError('8095 plugin startup and business API not ready')


def initialize_profile(name, value):
    assert value['active'] is None and name not in value['profiles']
    port_free()
    folder = directory(name)
    assert not folder.exists(), 'unregistered profile directory; inspect before proceeding'
    run_id = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ').lower() + '-' + secrets.token_hex(4)
    stem = 'qsl-m7-04-' + name + '-' + run_id
    p = {'base': BASE, 'profile': name, 'runId': run_id, 'container': stem, 'volume': stem,
         'databaseContainer': stem + '-mysql', 'databaseVolume': stem + '-mysql',
         'network': stem + '-network', 'haloImage': IMAGE, 'mysqlImage': MYSQL_IMAGE, 'state': 'CREATING'}
    identity(p, name)
    assert not ({stem, stem + '-mysql'} & set(docker('ps', '-a', '--format', '{{.Names}}').splitlines()))
    assert not ({stem, stem + '-mysql'} & set(docker('volume', 'ls', '--format', '{{.Name}}').splitlines()))
    assert p['network'] not in docker('network', 'ls', '--format', '{{.Name}}').splitlines()
    folder.mkdir()
    write(folder / 'environment.json', p)
    write(folder / 'credentials.json', {'admin': {'name': 'm704-' + name + '-admin',
                                                  'password': 'M704!' + secrets.token_hex(20)}})
    password = secrets.token_hex(24)
    (folder / 'mysql.env').write_text('MYSQL_DATABASE=halo\nMYSQL_USER=halo\nMYSQL_PASSWORD=' + password
        + '\nMYSQL_ROOT_PASSWORD=' + secrets.token_hex(24) + '\n', encoding='utf-8', newline='\n')
    (folder / 'halo.env').write_text('SPRING_R2DBC_URL=r2dbc:pool:mysql://halodb:3306/halo\n'
        + 'SPRING_R2DBC_USERNAME=halo\nSPRING_R2DBC_PASSWORD=' + password
        + '\nSPRING_SQL_INIT_PLATFORM=mysql\n', encoding='utf-8', newline='\n')
    value['profiles'][name] = run_id
    value['active'] = name
    write(MANIFEST, value)
    return p


def provision(p):
    """Resume only resources already named and labelled by this recorded creation."""
    assert p['state'] == 'CREATING' and manifest()['active'] == p['profile']
    if p['network'] not in docker('network', 'ls', '--format', '{{.Name}}').splitlines():
        docker('network', 'create', *label_args(p), p['network'])
    network(p)
    for name in (p['volume'], p['databaseVolume']):
        if name not in docker('volume', 'ls', '--format', '{{.Name}}').splitlines():
            docker('volume', 'create', *label_args(p), name)
        volume(p, name)
    folder = directory(p['profile'])
    names = docker('ps', '-a', '--format', '{{.Names}}').splitlines()
    if p['databaseContainer'] not in names:
        docker('run', '-d', '--name', p['databaseContainer'], *label_args(p), '--network', p['network'],
            '--network-alias', 'halodb', '--cpus', '0.5', '--memory', str(MEMORY), '--memory-swap', str(MEMORY),
            '--env-file', str(folder / 'mysql.env'), '-v', p['databaseVolume'] + ':/var/lib/mysql',
            MYSQL_IMAGE, *MYSQL_ARGS)
    else:
        db = container(p, True)
        if not db['State']['Running']:
            docker('start', p['databaseContainer'])
    database_ready(p)
    if p['container'] not in names:
        port_free()
        docker('run', '-d', '--name', p['container'], *label_args(p), '--network', p['network'],
            '--cpus', '1.5', '--memory', str(MEMORY), '--memory-swap', str(MEMORY),
            '-p', '127.0.0.1:8095:8090', '--env-file', str(folder / 'halo.env'), '-e', 'JVM_OPTS=' + JVM_OPTS,
            '-v', p['volume'] + ':/root/.halo2', '--entrypoint', 'sh', IMAGE, '-c', JAVA_ENTRYPOINT,
            '--halo.external-url=' + EXTERNAL)
    else:
        halo = container(p)
        if not halo['State']['Running']:
            port_free()
            docker('start', p['container'])
    validate_profile(p['profile'], True)
    health()
    anonymous = Client(profile=p['profile'])
    credentials = read(folder / 'credentials.json')
    status, page = anonymous.raw('GET', '/system/setup', accept='text/html')
    if status == 200:
        target()
        data = {**credentials['admin'], 'username': credentials['admin']['name'],
                'email': credentials['admin']['name'] + '@example.invalid',
                'siteTitle': 'QSL M7-04 ' + p['profile'], 'language': 'zh-CN', 'externalUrl': EXTERNAL}
        data.pop('name')
        csrf = re.search(r'name="_csrf"[^>]*value="([^"]+)"', page)
        if csrf:
            data['_csrf'] = csrf.group(1)
        anonymous.call('POST', '/system/setup', urllib.parse.urlencode(data), expected=(200, 204),
                       media='application/x-www-form-urlencoded')
    else:
        assert status == 302, 'unexpected native setup state'
    client_for(p['profile'])
    p['state'] = 'READY'
    write(folder / 'environment.json', p)
    print('PASS 8095 new profile ready:', p['profile'], p['runId'], flush=True)


def switch(name):
    assert name in PROFILES
    PRIVATE.mkdir(parents=True, exist_ok=True)
    if not MANIFEST.exists():
        assert name == 'source' and not any(PRIVATE.iterdir()), 'initial profile must be a new source'
        write(MANIFEST, {'base': BASE, 'active': None, 'profiles': {}})
    value = manifest()
    if value['active'] == name and pointer(name)['state'] == 'CREATING':
        for other in value['profiles']:
            if other != name:
                validate_profile(other, False)
        provision(pointer(name))
        return
    validate_all()
    if value['active'] == name:
        print('PASS 8095 profile already active:', name, flush=True)
        return
    if name not in value['profiles']:
        assert not directory(name).exists(), 'unregistered target directory'
    current = value['active']
    if current is not None:
        p, _ = validate_profile(current, True)
        docker('stop', '-t', '30', p['container'])
        assert not container(p)['State']['Running'] and container(p, True)['State']['Running']
        docker('stop', '-t', '60', p['databaseContainer'])
        validate_profile(current, False)
        value['active'] = None
        write(MANIFEST, value)
    port_free()
    if name not in value['profiles']:
        provision(initialize_profile(name, value))
        return
    p, _ = validate_profile(name, False)
    docker('start', p['databaseContainer'])
    database_ready(p)
    assert not container(p)['State']['Running']
    port_free()
    docker('start', p['container'])
    validate_profile(name, True)
    value['active'] = name
    write(MANIFEST, value)
    health()
    if p.get('version'):
        ready(client_for(name), p['version'])
    print('PASS 8095 profile active:', name, p['runId'], flush=True)


def install(path):
    jar, version = artifact(path)
    name, p, _ = active()
    _install_artifact(jar, version, name, p, 'ordinary')


def probe_artifact(path):
    """Accept only the M7-04 test package and its three indexed recovery probes."""
    jar = Path(path).resolve(strict=True)
    assert jar.parent == (ROOT / 'build/libs').resolve()
    assert jar.name == 'qsl-management-' + PROBE_VERSION + '-halo-test.jar'
    ordinary, version = artifact(jar.with_name('qsl-management-' + PROBE_VERSION + '.jar'))
    assert ordinary != jar and version == PROBE_VERSION
    probes = {
        'com.bi1kbu.qsl.importlog.M3ImportProbeEndpoint',
        'com.bi1kbu.qsl.bulkfill.M3FillProbeEndpoint',
        'com.bi1kbu.qsl.cardbuild.M4CardBuildProbeEndpoint',
    }
    with zipfile.ZipFile(jar) as archive:
        names = archive.namelist()
        assert len(names) == len(set(names)), 'duplicate entries in test package'
        descriptor = archive.read('plugin.yaml').decode('utf-8')
        declared = re.search(r'(?m)^  version:\s*["\']?([^\s"\']+)', descriptor)
        assert declared and declared.group(1) == PROBE_VERSION, 'test package version mismatch'
        index = {line.strip() for line in archive.read('META-INF/plugin-components.idx').decode('utf-8').splitlines()}
        assert probes <= index, 'recovery probes missing from component index'
        assert all(probe.replace('.', '/') + '.class' in names for probe in probes), 'recovery probe classes missing'
    return jar, PROBE_VERSION


def install_probe(path):
    name, p, _ = active()
    assert name == 'source', 'test packages are restricted to the verified 8095 source'
    jar, version = probe_artifact(path)
    assert p.get('version') == version, 'install the same-version ordinary source package first'
    installed = client_for(name).call('GET', PLUGIN)
    assert installed['spec']['version'] == version, 'active source package version differs'
    _install_artifact(jar, version, name, p, 'probe')


def _install_artifact(jar, version, name, p, kind):
    assert kind in ('ordinary', 'probe')
    assert kind != 'probe' or name == 'source'
    health()
    admin = client_for(name)
    status, _ = admin.raw('GET', PLUGIN)
    assert status in (200, 404), 'plugin lookup failed'
    boundary = 'm704-' + secrets.token_hex(16)
    body = (f'--{boundary}\r\nContent-Disposition: form-data; name="source"\r\n\r\nFILE\r\n'
            f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{jar.name}"\r\n'
            'Content-Type: application/java-archive\r\n\r\n').encode('utf-8')
    body += jar.read_bytes() + f'\r\n--{boundary}--\r\n'.encode('ascii')
    target()
    action = '/plugins/qsl-management/upgrade' if status == 200 else '/plugins/install'
    admin.call('POST', CONSOLE + action, body, expected=(200, 201), media='multipart/form-data; boundary=' + boundary)
    if not admin.call('GET', PLUGIN)['spec']['enabled']:
        target()
        admin.call('PUT', CONSOLE + '/plugins/qsl-management/plugin-state', {'enable': True})
    target()
    docker('restart', '-t', '30', p['container'])
    target()
    health()
    ready(client_for(name), version)
    p.update(version=version, artifactKind=kind, artifactSha256=hashlib.sha256(jar.read_bytes()).hexdigest())
    write(directory(name) / 'environment.json', p)
    print('PASS 8095', kind, 'plugin installed and restarted:', name, version, flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=['setup', 'switch-source', 'switch-target', 'switch-native',
                                       'target', 'readiness', 'install', 'install-probe', 'users'])
    parser.add_argument('jar', nargs='?')
    args = parser.parse_args()
    if (args.mode in ('install', 'install-probe')) != bool(args.jar):
        parser.error('install/install-probe require exactly one jar; other modes accept no jar')
    if args.mode == 'setup' or args.mode.startswith('switch-'):
        switch('source' if args.mode == 'setup' else args.mode.removeprefix('switch-'))
    elif args.mode == 'install':
        install(args.jar)
    elif args.mode == 'install-probe':
        install_probe(args.jar)
    elif args.mode == 'users':
        provision_users()
    elif args.mode == 'readiness':
        name, p, _ = active()
        database_ready(p)
        health()
        ready(client_for(name), p['version'])
        print('PASS 8095 Halo, MySQL and ordinary plugin ready:', name)
    else:
        name, p, _ = active()
        validate_all()
        print('PASS 8095 active target:', name, p['runId'])


if __name__ == '__main__':
    main()
