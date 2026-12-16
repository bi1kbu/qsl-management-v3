"""FUT-10-only Halo 2.27.2/H2 test environment on localhost:8098; no SMTP."""

import argparse
from datetime import datetime, timezone
import hashlib
import http.cookiejar
import json
from pathlib import Path
import re
import secrets
import socket
import subprocess
import time
import urllib.error
import urllib.parse
import urllib.request
import zipfile

from m0_smoke import ROOT, NoRedirect, encrypt_password

BASE = 'http://127.0.0.1:8098'
PRIVATE = ROOT / '.dev/fut10'
POINTER = PRIVATE / 'environment.json'
CREDENTIALS = PRIVATE / 'credentials.json'
IMAGE = 'halohub/halo:2.27.2@sha256:a804c41779c9ee8b19465dda57081d58ae0bc4d3e49bece7f50cf42cf0366958'
LABEL = 'qsl.fut10'
CONSOLE = '/apis/api.console.halo.run/v1alpha1'
UC = '/apis/uc.api.halo.run/v1alpha1'
PLUGIN = '/apis/plugin.halo.run/v1alpha1/plugins/qsl-management-v3'


def read(path):
    return json.loads(Path(path).read_text(encoding='utf-8'))


def write(path, value):
    Path(path).parent.mkdir(parents=True, exist_ok=True)
    Path(path).write_text(json.dumps(value, ensure_ascii=False, indent=2) + '\n', encoding='utf-8', newline='\n')


def docker(*args):
    result = subprocess.run(['docker', *args], capture_output=True, timeout=150)
    if result.returncode:
        raise RuntimeError('Docker ' + args[0] + ' failed: ' + result.stderr.decode('utf-8').strip())
    return result.stdout.decode('utf-8').strip()


def target():
    p = read(POINTER)
    assert p['base'] == BASE and re.fullmatch(r'qsl-fut10-\d{8}t\d{6}z-[0-9a-f]{8}', p['container'])
    assert p['container'] == p['volume'] and p['network'] == p['container'] + '-network'
    info = json.loads(docker('inspect', p['container']))[0]
    assert info['Config']['Image'] == IMAGE and info['Config']['Labels'][LABEL] == p['container']
    assert info['HostConfig']['PortBindings'] == {'8090/tcp': [{'HostIp': '127.0.0.1', 'HostPort': '8098'}]}
    assert len(info['Mounts']) == 1 and info['Mounts'][0]['Name'] == p['volume']
    assert info['Mounts'][0]['Destination'] == '/root/.halo2'
    assert set(info['NetworkSettings']['Networks']) == {p['network']}
    return p, info


class Client:
    def __init__(self, user=None):
        self.user = user
        PRIVATE.mkdir(parents=True, exist_ok=True)
        self.jar = http.cookiejar.LWPCookieJar(str(PRIVATE / (user['name'] + '.cookies'))) if user else http.cookiejar.CookieJar()
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.jar), NoRedirect())
        if user:
            self.login()

    def raw(self, method, path, data=None, media='application/json', headers=None, timeout=120, accept='application/json'):
        assert path.startswith('/') and not path.startswith('//')
        request_headers = {'Accept': accept, 'X-Requested-With': 'XMLHttpRequest'}
        request_headers.update(headers or {})
        if data is not None:
            request_headers['Content-Type'] = media
            if media == 'application/json':
                data = json.dumps(data, ensure_ascii=False).encode('utf-8')
            elif isinstance(data, str):
                data = data.encode('utf-8')
        request = urllib.request.Request(BASE + path, data=data, headers=request_headers, method=method)
        try:
            with self.opener.open(request, timeout=timeout) as response:
                status, body = response.status, response.read()
        except urllib.error.HTTPError as error:
            status, body = error.code, error.read()
        try:
            value = json.loads(body)
        except (ValueError, UnicodeDecodeError):
            value = body.decode('utf-8', errors='strict')
        return status, value

    def call(self, method, path, data=None, expected=(200,), **kwargs):
        status, value = self.raw(method, path, data, **kwargs)
        if status not in expected:
            # Do not leak passwords, invitation tokens or user fields from arbitrary responses.
            raise RuntimeError(f'{method} {path}: HTTP {status}, expected {expected}')
        return value

    def login(self):
        identity_path = UC + '/users/-'
        if Path(self.jar.filename).exists():
            self.jar.load(ignore_discard=True, ignore_expires=True)
            status, value = self.raw('GET', identity_path)
            if status == 200 and value.get('user', value).get('metadata', {}).get('name') == self.user['name']:
                return
        page = self.call('GET', '/login')
        csrf = re.search(r'name="_csrf"[^>]*value="([^"]+)"', page)
        assert csrf, 'Native login CSRF missing'
        data = urllib.parse.urlencode({'username': self.user['name'], 'password': encrypt_password(self.user['password'], page),
                                      '_csrf': csrf.group(1), 'remember-me': 'true'})
        result = self.raw('POST', '/login', data, media='application/x-www-form-urlencoded')
        if result[0] == 401 and isinstance(result[1], dict) and result[1].get('detail') == 'Too many requests.':
            print('WAIT native login rate limit; one retry after 61 seconds', flush=True)
            time.sleep(30)
            time.sleep(31)
            result = self.raw('POST', '/login', data, media='application/x-www-form-urlencoded')
        assert result[0] == 200, f'Native login HTTP {result[0]}'
        value = self.call('GET', identity_path)
        assert value.get('user', value)['metadata']['name'] == self.user['name']
        self.jar.save(ignore_discard=True, ignore_expires=True)


def admin():
    return Client(read(CREDENTIALS)['admin'])


def health():
    client = Client()
    for _ in range(180):
        try:
            if client.raw('GET', '/actuator/health/readiness', timeout=3)[0] == 200:
                return
        except (urllib.error.URLError, TimeoutError, ConnectionError):
            pass
        time.sleep(1)
    raise TimeoutError('8098 readiness timed out')


def setup():
    PRIVATE.mkdir(parents=True, exist_ok=True)
    if not POINTER.exists():
        with socket.socket() as probe:
            assert probe.connect_ex(('127.0.0.1', 8098)) != 0, '8098 in use; existing environment untouched'
        name = 'qsl-fut10-' + datetime.now(timezone.utc).strftime('%Y%m%dt%H%M%Sz') + '-' + secrets.token_hex(4)
        p = {'base': BASE, 'container': name, 'volume': name, 'network': name + '-network', 'image': IMAGE}
        assert name not in docker('ps', '-a', '--format', '{{.Names}}').splitlines()
        assert name not in docker('volume', 'ls', '--format', '{{.Name}}').splitlines()
        docker('network', 'create', '--label', LABEL + '=' + name, p['network'])
        docker('volume', 'create', '--label', LABEL + '=' + name, name)
        docker('run', '-d', '--name', name, '--label', LABEL + '=' + name, '--network', p['network'],
               '--cpus', '1.5', '--memory', '1g', '--memory-swap', '1g', '--restart', 'no',
               '-p', '127.0.0.1:8098:8090', '-e', 'JVM_OPTS=-Xms256m -Xmx512m', '-v', name + ':/root/.halo2', IMAGE,
               '--halo.external-url=' + BASE, '--spring.r2dbc.url=r2dbc:h2:file:////root/.halo2/db/halo?MODE=MySQL&DB_CLOSE_ON_EXIT=FALSE',
               '--spring.sql.init.platform=h2')
        write(POINTER, p)
        print('Created independent 8098 Halo/H2 container and volume', flush=True)
    p, info = target()
    if not info['State']['Running']:
        docker('start', p['container'])
    health()
    if not CREDENTIALS.exists():
        write(CREDENTIALS, {'admin': {'name': 'fut10-admin', 'password': 'Fut10!' + secrets.token_hex(20)}})
    user = read(CREDENTIALS)['admin']
    client = Client()
    status, page = client.raw('GET', '/system/setup', accept='text/html')
    if status == 200:
        csrf = re.search(r'name="_csrf"[^>]*value="([^"]+)"', page)
        assert csrf, 'Setup CSRF missing'
        data = {'username': user['name'], 'password': user['password'], 'email': 'fut10-admin@example.invalid',
                'siteTitle': 'QSL FUT-10 认领与邀请联调', 'language': 'zh-CN', 'externalUrl': BASE, '_csrf': csrf.group(1)}
        client.call('POST', '/system/setup', urllib.parse.urlencode(data), media='application/x-www-form-urlencoded', expected=(200, 204))
    else:
        assert status == 302, f'Unexpected setup HTTP {status}'
    admin()
    print('PASS 8098 native setup and admin session; no SMTP configured', flush=True)


def install(jar):
    target()
    client = admin()
    with zipfile.ZipFile(jar) as archive:
        descriptor = archive.read('plugin.yaml').decode('utf-8')
    version = re.search(r'(?m)^  version:\s*(\S+)', descriptor).group(1).strip('"')
    status, plugin = client.raw('GET', PLUGIN)
    assert status in (200, 404)
    previous_start = plugin.get('status', {}).get('lastStartTime') if status == 200 else None
    action = '/plugins/qsl-management-v3/upgrade' if status == 200 else '/plugins/install'
    boundary = 'fut10-' + secrets.token_hex(12)
    payload = (f'--{boundary}\r\nContent-Disposition: form-data; name="source"\r\n\r\nFILE\r\n'
               f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{jar.name}"\r\n'
               'Content-Type: application/java-archive\r\n\r\n').encode('utf-8') + jar.read_bytes() + f'\r\n--{boundary}--\r\n'.encode('utf-8')
    client.call('POST', CONSOLE + action, payload, media='multipart/form-data; boundary=' + boundary, expected=(200, 201))
    plugin = client.call('GET', PLUGIN)
    if not plugin['spec'].get('enabled'):
        client.call('PUT', CONSOLE + '/plugins/qsl-management-v3/plugin-state', {'enable': True})
    for _ in range(120):
        plugin = client.call('GET', PLUGIN)
        if (plugin['spec']['version'] == version and plugin.get('status', {}).get('phase') == 'STARTED'
                and plugin.get('status', {}).get('lastStartTime') != previous_start
                and client.raw('GET', '/apis/console.api.qsl.halo.run/v1alpha1/instances')[0] == 200):
            write(PRIVATE / 'deployment.json', {'version': version, 'sha256': hashlib.sha256(jar.read_bytes()).hexdigest(),
                  'at': datetime.now(timezone.utc).isoformat(), 'phase': 'STARTED', 'base': BASE})
            print('PASS 8098 native plugin install: ' + version, flush=True)
            return
        time.sleep(1)
    raise TimeoutError('8098 plugin did not reach STARTED and usable API')


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('action', choices=['setup', 'install', 'status'])
    parser.add_argument('--jar', type=Path)
    args = parser.parse_args()
    if args.action == 'setup':
        setup()
    elif args.action == 'install':
        assert args.jar and args.jar.is_file()
        install(args.jar)
    else:
        p, info = target()
        print(json.dumps({'base': BASE, 'container': p['container'], 'running': info['State']['Running']}, ensure_ascii=False))
