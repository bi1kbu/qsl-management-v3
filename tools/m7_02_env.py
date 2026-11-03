"""Fixed 8093 performance environment; never mutates the 8091/8092 volumes."""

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
import uuid
import zipfile

from m0_recovery import DATABASE_ARGUMENTS, IMAGE, JAVA_ENTRYPOINT, docker
from m0_smoke import API, CONSOLE, ROOT, NoRedirect, encrypt_password
from m6_05_recovery import write

BASE = 'http://127.0.0.1:8093'
PROFILE = os.environ.get('QSL_M702_PROFILE', 'shards')
PROFILE_ROOTS = {'baseline': '.dev/m7-02', 'upgrade': '.dev/m7-02-upgrade',
                 'shards': '.dev/m7-02-shards', 'mysql': '.dev/m7-02-mysql',
                 'mysql-1g': '.dev/m7-02-mysql-1g', 'mysql-cpu': '.dev/m7-02-mysql-cpu',
                 'mysql-64': '.dev/m7-02-mysql-64', 'mysql-hotspots': '.dev/m7-02-mysql-hotspots', 'mysql-read': '.dev/m7-02-mysql-read'}
assert PROFILE in PROFILE_ROOTS, 'unknown M7-02 isolated environment profile'
PRIVATE = ROOT / PROFILE_ROOTS[PROFILE]
POINTER = PRIVATE / 'environment.json'
CREDENTIALS = PRIVATE / 'credentials.json'
PLUGIN = '/apis/plugin.halo.run/v1alpha1/plugins/qsl-management'
VERSION = {'baseline': '3.0.0-m6.5.0', 'mysql-cpu': '3.0.0-m7.2.0-cpu',
           'mysql-64': '3.0.0-m7.2.1', 'mysql-hotspots': '3.0.0-m7.2.1', 'mysql-read': '3.0.0-m7.2.3'}.get(PROFILE, '3.0.0-m7.2.0')
JAR = ROOT / 'build/libs' / ('qsl-management-' + VERSION + '.jar')
MYSQL_PROFILE = PROFILE in ('mysql', 'mysql-1g', 'mysql-cpu', 'mysql-64', 'mysql-hotspots', 'mysql-read')
MEMORY = ((1536 if PROFILE == 'mysql' else 1024) if MYSQL_PROFILE else 4096) * 1024 ** 2
CPUS = 1.5 if MYSQL_PROFILE else 2
HEAP_MIB = (768 if PROFILE == 'mysql' else 512) if MYSQL_PROFILE else 2048
MYSQL_MEMORY = 1024 ** 3 if PROFILE in ('mysql-1g', 'mysql-cpu', 'mysql-64', 'mysql-hotspots', 'mysql-read') else 512 * 1024 ** 2
JVM_OPTS = f'-Xms256m -Xmx{HEAP_MIB}m' if MYSQL_PROFILE else '-Xms256m -Xmx2g'
LABEL = 'qsl.m7-02'


def read(path):
    return json.loads(path.read_text(encoding='utf-8'))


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
        started = time.perf_counter()
        req = urllib.request.Request(BASE + path, data=data, headers=headers, method=method)
        try:
            with self.opener.open(req, timeout=timeout) as response:
                status, body = response.status, response.read()
        except urllib.error.HTTPError as error:
            status, body = error.code, error.read()
        elapsed = time.perf_counter() - started
        try:
            value = json.loads(body)
        except (ValueError, UnicodeDecodeError):
            value = body.decode('utf-8')
        return status, value, elapsed, len(body)

    def call(self, method, path, data=None, expected=(200,), **kwargs):
        status, value, _, _ = self.raw(method, path, data, **kwargs)
        if status not in expected:
            write(PRIVATE / 'last-http-failure.json', {'method': method, 'path': path, 'status': status, 'response': value})
            raise RuntimeError(f'{method} {path}: HTTP {status}; details saved privately')
        return value

    def login(self):
        if self.jar.filename and Path(self.jar.filename).exists():
            self.jar.load(ignore_discard=True)
            status, principal, _, _ = self.raw('GET', CONSOLE + '/users/-')
            if status == 200 and principal.get('user', {}).get('metadata', {}).get('name') == self.user['name']:
                return
        page = self.call('GET', '/login')
        csrf = re.search(r'name="_csrf"[^>]*value="([^"]+)"', page)
        assert csrf, 'native login CSRF missing'
        data = urllib.parse.urlencode({'username': self.user['name'],
            'password': encrypt_password(self.user['password'], page), '_csrf': csrf.group(1), 'remember-me': 'true'})
        result = self.raw('POST', '/login', data, media='application/x-www-form-urlencoded')
        if result[0] == 401 and isinstance(result[1], dict) and result[1].get('detail') == 'Too many requests.':
            print('WAIT native login rate limit before measurement', flush=True)
            time.sleep(30)
            time.sleep(31)
            result = self.raw('POST', '/login', data, media='application/x-www-form-urlencoded')
        assert result[0] == 200, 'native session login failed'
        principal = self.call('GET', CONSOLE + '/users/-')
        assert principal['user']['metadata']['name'] == self.user['name']
        self.jar.save(ignore_discard=True, ignore_expires=True)


def target():
    p = read(POINTER)
    assert p['base'] == BASE and p['container'].startswith('qsl-m7-02-') and p['volume'] == p['container']
    raw = json.loads(docker('inspect', p['container']))[0]
    host = raw['HostConfig']
    assert raw['Config']['Image'] == IMAGE and raw['Config']['Labels'][LABEL] == p['runId']
    assert host['PortBindings'] == {'8090/tcp': [{'HostIp': '127.0.0.1', 'HostPort': '8093'}]}
    assert host['Memory'] == MEMORY and host['MemorySwap'] == MEMORY and host['NanoCpus'] == int(CPUS * 1_000_000_000)
    assert 'JVM_OPTS=' + JVM_OPTS in raw['Config']['Env']
    assert [m['Name'] for m in raw['Mounts'] if m['Destination'] == '/root/.halo2'] == [p['volume']]
    volume = json.loads(docker('volume', 'inspect', p['volume']))[0]
    assert volume['Labels'][LABEL] == p['runId']
    if MYSQL_PROFILE:
        from m7_02_mysql import validate_database
        validate_database(p, raw)
    return p, raw


def health():
    started = time.monotonic()
    for _ in range(180):
        try:
            if Client().raw('GET', '/actuator/health/readiness', timeout=3)[0] == 200:
                return time.monotonic() - started
        except (urllib.error.URLError, TimeoutError, ConnectionError):
            pass
        time.sleep(1)
    raise TimeoutError('8093 Halo readiness not reached')


def ready(admin):
    _, info = target()
    boot = datetime.fromisoformat(info['State']['StartedAt'].replace('Z', '+00:00'))
    for _ in range(90):
        status, plugin, _, _ = admin.raw('GET', PLUGIN)
        if status == 200:
            started = plugin.get('status', {}).get('lastStartTime')
            if (plugin['spec']['version'] == VERSION and plugin['spec']['enabled']
                    and plugin.get('status', {}).get('phase') == 'STARTED' and started
                    and datetime.fromisoformat(started.replace('Z', '+00:00')) >= boot
                    and admin.raw('GET', API + '/instances')[0] == 200):
                return
        time.sleep(1)
    raise TimeoutError('8093 current plugin startup and business route not ready')


def setup():
    PRIVATE.mkdir(parents=True, exist_ok=True)
    if MYSQL_PROFILE:
        from m7_02_mysql import ensure_containers
        ensure_containers()
    if not POINTER.exists():
        with socket.socket() as probe:
            assert probe.connect_ex(('127.0.0.1', 8093)) != 0, '8093 already in use'
        run_id = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ').lower() + '-' + secrets.token_hex(4)
        name = 'qsl-m7-02-' + run_id
        assert name not in docker('ps', '-a', '--format', '{{.Names}}').splitlines()
        assert name not in docker('volume', 'ls', '--format', '{{.Name}}').splitlines()
        p = {'base': BASE, 'runId': run_id, 'container': name, 'volume': name, 'stage': 'allocated'}
        write(POINTER, p)
        docker('volume', 'create', '--label', LABEL + '=' + run_id, name)
        docker('run', '-d', '--name', name, '--label', LABEL + '=' + run_id,
               '--cpus', '2', '--memory', '4g', '--memory-swap', '4g',
               '-p', '127.0.0.1:8093:8090', '-v', name + ':/root/.halo2',
               '-e', 'JVM_OPTS=-Xms256m -Xmx2g', '--entrypoint', 'sh', IMAGE,
               '-c', JAVA_ENTRYPOINT, '--halo.external-url=http://localhost:8093', *DATABASE_ARGUMENTS)
    p, _ = target()
    artifact_sha = hashlib.sha256(JAR.read_bytes()).hexdigest()
    if p.get('artifactSha256'):
        assert p['artifactSha256'] == artifact_sha, 'local artifact changed; start a separately identified measurement'
    health()
    if not CREDENTIALS.exists():
        write(CREDENTIALS, {'admin': {'name': 'm702-admin', 'password': 'M702!' + secrets.token_hex(20)}})
    credentials = read(CREDENTIALS)
    anonymous = Client()
    status, page, _, _ = anonymous.raw('GET', '/system/setup', accept='text/html')
    if status == 200:
        data = {**credentials['admin'], 'username': credentials['admin']['name'],
                'email': 'm702-admin@example.invalid', 'siteTitle': 'QSL M7-02 性能测试',
                'language': 'zh-CN', 'externalUrl': 'http://localhost:8093'}
        data.pop('name')
        csrf = re.search(r'name="_csrf"[^>]*value="([^"]+)"', page)
        if csrf:
            data['_csrf'] = csrf.group(1)
        anonymous.call('POST', '/system/setup', urllib.parse.urlencode(data), expected=(200, 204),
                       media='application/x-www-form-urlencoded')
    else:
        assert status == 302, 'unexpected native setup state'
    admin = Client(credentials['admin'])
    status, _, _, _ = admin.raw('GET', PLUGIN)
    if status == 404:
        with zipfile.ZipFile(JAR) as archive:
            assert not any('ProbeEndpoint' in name for name in archive.namelist())
        boundary = 'm702-' + uuid.uuid4().hex
        body = (f'--{boundary}\r\nContent-Disposition: form-data; name="source"\r\n\r\nFILE\r\n'
                f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{JAR.name}"\r\n'
                'Content-Type: application/java-archive\r\n\r\n').encode('utf-8')
        body += JAR.read_bytes() + f'\r\n--{boundary}--\r\n'.encode('ascii')
        admin.call('POST', CONSOLE + '/plugins/install', body, expected=(200, 201),
                   media='multipart/form-data; boundary=' + boundary)
        plugin = admin.call('GET', PLUGIN)
        if not plugin['spec']['enabled']:
            admin.call('PUT', CONSOLE + '/plugins/qsl-management/plugin-state', {'enable': True})
        ready(admin)
        docker('restart', '-t', '30', p['container'])
        health()
        admin = Client(credentials['admin'])
    else:
        assert status == 200
    ready(admin)
    p.update(stage='ready', artifactSha256=artifact_sha)
    write(POINTER, p)
    _, raw = target()
    report = {**p, 'passed': True, 'version': VERSION, 'image': IMAGE, 'cpus': CPUS,
              'containerMemoryBytes': MEMORY, 'swapDisabled': True, 'heapMaximumBytes': HEAP_MIB * 1024 ** 2,
              'startedAt': raw['State']['StartedAt'], 'otherEnvironmentsTargeted': False}
    if MYSQL_PROFILE:
        from m7_02_mysql import database_evidence
        report.update(database_evidence(p))
    write(ROOT / 'docs/delivery/evidence' / ('m7-02-environment-' + p['runId'] + '.json'), report)
    print('PASS 8093 ready:', p['container'], 'profile=' + PROFILE, flush=True)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=['setup', 'check'])
    mode = parser.parse_args().mode
    if mode == 'setup':
        setup()
    else:
        target()
        ready(Client(read(CREDENTIALS)['admin']))
        print('PASS 8093 target and ordinary plugin ready', flush=True)
