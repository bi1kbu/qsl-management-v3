"""Isolated M7-03 Halo/MySQL environment on localhost:8094."""

import argparse
from datetime import datetime, timezone
import hashlib
import http.cookiejar
import json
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
from m0_smoke import API, CONSOLE, ROOT, NoRedirect, encrypt_password

BASE = 'http://127.0.0.1:8094'
PRIVATE = ROOT / '.dev/m7-03'
POINTER = PRIVATE / 'environment.json'
CREDENTIALS = PRIVATE / 'credentials.json'
LABEL = 'qsl.m7-03'
MYSQL_IMAGE = 'registry-1.docker.io/library/mysql@sha256:a0225d1ea6631c8bc2385dc4c2faba17bbf1834ecf369e1659a9a382bd8d5dd7'
MYSQL_ARGS = ['--character-set-server=utf8mb4', '--collation-server=utf8mb4_bin',
              '--max-connections=30', '--innodb-buffer-pool-size=134217728']
MEMORY = 1024 ** 3
JVM_OPTS = '-Xms256m -Xmx512m'
PLUGIN = '/apis/plugin.halo.run/v1alpha1/plugins/qsl-management'


def write(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + '\n', encoding='utf-8', newline='\n')


def read(path):
    return json.loads(path.read_text(encoding='utf-8'))


def inspect(*args):
    return json.loads(docker(*args))[0]


def validate_identity(p):
    run_id = p['runId']
    assert re.fullmatch(r'\d{8}t\d{6}z-[0-9a-f]{8}', run_id)
    name = 'qsl-m7-03-' + run_id
    assert p['base'] == BASE and p['container'] == p['volume'] == name
    assert p['databaseContainer'] == p['databaseVolume'] == name + '-mysql'
    assert p['network'] == name + '-network' and p['mysqlImage'] == MYSQL_IMAGE


def validate_volume(name, run_id):
    volume = inspect('volume', 'inspect', name)
    assert volume['Name'] == name and volume['Labels'][LABEL] == run_id


def validate_network(p):
    network = inspect('network', 'inspect', p['network'])
    assert network['Name'] == p['network'] and network['Labels'][LABEL] == p['runId']
    assert not network['Internal']


def validate_container(p, name, image, cpus, mount, port):
    raw = inspect('inspect', name)
    host = raw['HostConfig']
    assert raw['Name'] == '/' + name and raw['Config']['Image'] == image
    assert raw['Config']['Labels'][LABEL] == p['runId']
    assert host['Memory'] == host['MemorySwap'] == MEMORY and host['NanoCpus'] == cpus
    assert not host['Privileged'] and (host['PortBindings'] or {}) == port
    assert len(raw['Mounts']) == 1 and raw['Mounts'][0]['Type'] == 'volume'
    assert (raw['Mounts'][0]['Name'], raw['Mounts'][0]['Destination']) == mount
    assert set(raw['NetworkSettings']['Networks']) == {p['network']}
    return raw


def database(p):
    validate_identity(p)
    validate_network(p)
    validate_volume(p['databaseVolume'], p['runId'])
    db = validate_container(p, p['databaseContainer'], MYSQL_IMAGE, 500_000_000,
                            (p['databaseVolume'], '/var/lib/mysql'), {})
    assert db['Config']['Cmd'] == MYSQL_ARGS
    assert 'halodb' in db['NetworkSettings']['Networks'][p['network']]['Aliases']
    return db


def target():
    p = read(POINTER)
    validate_identity(p)
    db = database(p)
    validate_volume(p['volume'], p['runId'])
    halo = validate_container(p, p['container'], IMAGE, 1_500_000_000,
                              (p['volume'], '/root/.halo2'),
                              {'8090/tcp': [{'HostIp': '127.0.0.1', 'HostPort': '8094'}]})
    env = halo['Config']['Env']
    assert 'JVM_OPTS=' + JVM_OPTS in env
    assert 'SPRING_R2DBC_URL=r2dbc:pool:mysql://halodb:3306/halo' in env
    assert 'SPRING_SQL_INIT_PLATFORM=mysql' in env
    assert halo['Config']['Entrypoint'] == ['sh']
    assert halo['Config']['Cmd'] == ['-c', JAVA_ENTRYPOINT, '--halo.external-url=http://localhost:8094']
    assert halo['State']['Running'] and db['State']['Running']
    return p, halo


def database_ready(p):
    for _ in range(180):
        db = database(p)
        if not db['State']['Running']:
            raise RuntimeError('MySQL stopped during startup')
        try:
            result = docker('exec', p['databaseContainer'], 'sh', '-c',
                'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql --user=halo --host=127.0.0.1 --protocol=tcp '
                '--batch --raw --skip-column-names halo -e "SELECT VERSION()"')
            if result == '8.4.13':
                return
            raise RuntimeError('Unexpected MySQL version: ' + result)
        except RuntimeError as error:
            if not any(code in str(error) for code in ('ERROR 2002 ', 'ERROR 2003 ')):
                raise
        time.sleep(1)
    raise TimeoutError('MySQL readiness timed out')


class Client:
    def __init__(self, user=None):
        self.user = user
        self.jar = http.cookiejar.LWPCookieJar(str(PRIVATE / (user['name'] + '.cookies'))) if user else http.cookiejar.CookieJar()
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.jar), NoRedirect())
        if user:
            self.login()

    def raw(self, method, path, data=None, media='application/json', timeout=120, accept='application/json'):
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
            value = json.loads(body)
        except (ValueError, UnicodeDecodeError):
            value = body.decode('utf-8')
        return status, value

    def call(self, method, path, data=None, expected=(200,), **kwargs):
        status, value = self.raw(method, path, data, **kwargs)
        if status not in expected:
            raise RuntimeError(f'{method} {path}: HTTP {status}')
        return value

    def login(self):
        if Path(self.jar.filename).exists():
            self.jar.load(ignore_discard=True, ignore_expires=True)
            status, principal = self.raw('GET', CONSOLE + '/users/-')
            if status == 200 and isinstance(principal, dict) and principal.get('user', {}).get('metadata', {}).get('name') == self.user['name']:
                return
        page = self.call('GET', '/login')
        csrf = re.search(r'name="_csrf"[^>]*value="([^"]+)"', page)
        assert csrf, 'native login CSRF missing'
        data = urllib.parse.urlencode({'username': self.user['name'], 'password': encrypt_password(self.user['password'], page),
                                       '_csrf': csrf.group(1), 'remember-me': 'true'})
        result = self.raw('POST', '/login', data, media='application/x-www-form-urlencoded')
        if result[0] == 401 and isinstance(result[1], dict) and result[1].get('detail') == 'Too many requests.':
            print('WAIT native login rate limit; one retry', flush=True)
            time.sleep(30)
            time.sleep(31)
            result = self.raw('POST', '/login', data, media='application/x-www-form-urlencoded')
        assert result[0] == 200, 'native session login failed'
        principal = self.call('GET', CONSOLE + '/users/-')
        assert principal['user']['metadata']['name'] == self.user['name']
        self.jar.save(ignore_discard=True, ignore_expires=True)


def health():
    for _ in range(180):
        try:
            if Client().raw('GET', '/actuator/health/readiness', timeout=3)[0] == 200:
                return
        except (urllib.error.URLError, TimeoutError, ConnectionError):
            pass
        time.sleep(1)
    raise TimeoutError('8094 Halo readiness timed out')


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
    raise TimeoutError('8094 plugin startup and business API not ready')


def setup():
    PRIVATE.mkdir(parents=True, exist_ok=True)
    if not POINTER.exists():
        with socket.socket() as probe:
            assert probe.connect_ex(('127.0.0.1', 8094)) != 0, '8094 already in use; no existing environment will be stopped'
        run_id = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ').lower() + '-' + secrets.token_hex(4)
        name = 'qsl-m7-03-' + run_id
        p = {'base': BASE, 'runId': run_id, 'container': name, 'volume': name,
             'databaseContainer': name + '-mysql', 'databaseVolume': name + '-mysql',
             'network': name + '-network', 'mysqlImage': MYSQL_IMAGE}
        validate_identity(p)
        assert not ({name, name + '-mysql'} & set(docker('ps', '-a', '--format', '{{.Names}}').splitlines()))
        assert not ({name, name + '-mysql'} & set(docker('volume', 'ls', '--format', '{{.Name}}').splitlines()))
        assert p['network'] not in docker('network', 'ls', '--format', '{{.Name}}').splitlines()
        write(POINTER, p)
        password = secrets.token_hex(24)
        (PRIVATE / 'mysql.env').write_text('MYSQL_DATABASE=halo\nMYSQL_USER=halo\nMYSQL_PASSWORD=' + password
            + '\nMYSQL_ROOT_PASSWORD=' + secrets.token_hex(24) + '\n', encoding='utf-8', newline='\n')
        (PRIVATE / 'halo.env').write_text('SPRING_R2DBC_URL=r2dbc:pool:mysql://halodb:3306/halo\n'
            + 'SPRING_R2DBC_USERNAME=halo\nSPRING_R2DBC_PASSWORD=' + password
            + '\nSPRING_SQL_INIT_PLATFORM=mysql\n', encoding='utf-8', newline='\n')
        docker('network', 'create', '--label', LABEL + '=' + run_id, p['network'])
        validate_network(p)
        for volume in (p['volume'], p['databaseVolume']):
            docker('volume', 'create', '--label', LABEL + '=' + run_id, volume)
            validate_volume(volume, run_id)
        docker('run', '-d', '--name', p['databaseContainer'], '--label', LABEL + '=' + run_id,
               '--network', p['network'], '--network-alias', 'halodb', '--cpus', '0.5', '--memory', str(MEMORY),
               '--memory-swap', str(MEMORY), '--env-file', str(PRIVATE / 'mysql.env'),
               '-v', p['databaseVolume'] + ':/var/lib/mysql', MYSQL_IMAGE, *MYSQL_ARGS)
        database_ready(p)
        validate_volume(p['volume'], run_id)
        with socket.socket() as probe:
            assert probe.connect_ex(('127.0.0.1', 8094)) != 0, '8094 became occupied'
        docker('run', '-d', '--name', name, '--label', LABEL + '=' + run_id, '--network', p['network'],
               '--cpus', '1.5', '--memory', str(MEMORY), '--memory-swap', str(MEMORY),
               '-p', '127.0.0.1:8094:8090', '--env-file', str(PRIVATE / 'halo.env'), '-e', 'JVM_OPTS=' + JVM_OPTS,
               '-v', name + ':/root/.halo2', '--entrypoint', 'sh', IMAGE, '-c', JAVA_ENTRYPOINT,
               '--halo.external-url=http://localhost:8094')
    p, _ = target()
    database_ready(p)
    health()
    if not CREDENTIALS.exists():
        write(CREDENTIALS, {'admin': {'name': 'm703-admin', 'password': 'M703!' + secrets.token_hex(20)}})
    credentials = read(CREDENTIALS)
    anonymous = Client()
    status, page = anonymous.raw('GET', '/system/setup', accept='text/html')
    if status == 200:
        target()
        data = {'username': credentials['admin']['name'], 'password': credentials['admin']['password'],
                'email': 'm703-admin@example.invalid', 'siteTitle': 'QSL M7-03 测试',
                'language': 'zh-CN', 'externalUrl': 'http://localhost:8094'}
        csrf = re.search(r'name="_csrf"[^>]*value="([^"]+)"', page)
        if csrf:
            data['_csrf'] = csrf.group(1)
        anonymous.call('POST', '/system/setup', urllib.parse.urlencode(data), expected=(200, 204),
                       media='application/x-www-form-urlencoded')
    else:
        assert status == 302, 'unexpected native setup state'
    Client(credentials['admin'])
    print('PASS 8094 Halo ready:', p['container'])


def artifact(path):
    path = Path(path).resolve(strict=True)
    assert path.parent == (ROOT / 'build/libs').resolve()
    match = re.fullmatch(r'qsl-management-(3\.0\.0-(?:m7\.\d+\.\d+|rc\.(?:[1-9]|1[0-9]|2[0-8])))\.jar', path.name)
    assert match, 'expected a normal M7 or rc.1 through rc.22 development jar under build/libs'
    with zipfile.ZipFile(path) as archive:
        assert not any('probe' in name.lower() for name in archive.namelist()), 'test probe prohibited'
        descriptor = archive.read('plugin.yaml').decode('utf-8')
        version = re.search(r'(?m)^  version:\s*["\']?([^\s"\']+)', descriptor)
        assert version and version.group(1) == match.group(1), 'jar version mismatch'
    return path, match.group(1)


def install(path):
    jar, version = artifact(path)
    p, _ = target()
    health()
    admin = Client(read(CREDENTIALS)['admin'])
    status, previous = admin.raw('GET', PLUGIN)
    assert status in (200, 404), 'plugin lookup failed'
    boundary = 'm703-' + secrets.token_hex(16)
    body = (f'--{boundary}\r\nContent-Disposition: form-data; name="source"\r\n\r\nFILE\r\n'
            f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{jar.name}"\r\n'
            'Content-Type: application/java-archive\r\n\r\n').encode('utf-8')
    body += jar.read_bytes() + f'\r\n--{boundary}--\r\n'.encode('ascii')
    target()
    action = '/plugins/qsl-management/upgrade' if status == 200 else '/plugins/install'
    admin.call('POST', CONSOLE + action, body, expected=(200, 201), media='multipart/form-data; boundary=' + boundary)
    plugin = admin.call('GET', PLUGIN)
    if not plugin['spec']['enabled']:
        target()
        admin.call('PUT', CONSOLE + '/plugins/qsl-management/plugin-state', {'enable': True})
    # Installation/upgrade requires a Halo restart to rebuild native indexes and plugin types.
    target()
    docker('restart', '-t', '30', p['container'])
    target()
    health()
    admin = Client(read(CREDENTIALS)['admin'])
    ready(admin, version)
    p.update(version=version, artifactSha256=hashlib.sha256(jar.read_bytes()).hexdigest())
    write(POINTER, p)
    print('PASS 8094 ordinary plugin installed and restarted:', version)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=['setup', 'target', 'readiness', 'install'])
    parser.add_argument('jar', nargs='?')
    args = parser.parse_args()
    if (args.mode == 'install') != bool(args.jar):
        parser.error('install requires exactly one jar; other modes accept no jar')
    if args.mode == 'setup':
        setup()
    elif args.mode == 'target':
        p, _ = target()
        print('PASS 8094 target:', p['container'])
    elif args.mode == 'readiness':
        p, _ = target()
        database_ready(p)
        health()
        ready(Client(read(CREDENTIALS)['admin']), p['version'])
        print('PASS 8094 Halo, MySQL and plugin ready')
    else:
        install(args.jar)
