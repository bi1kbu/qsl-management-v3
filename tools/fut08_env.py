"""One fresh FUT-08 MySQL/Halo environment on localhost:8096; preserve every old resource."""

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
from m0_smoke import API, CONSOLE, ROOT, NoRedirect
from m7_03_env import Client as NativeClient, MYSQL_IMAGE, MYSQL_ARGS, MEMORY, JVM_OPTS, PLUGIN

BASE = 'http://127.0.0.1:8096'
EXTERNAL = 'http://localhost:8096'
PRIVATE = ROOT / '.dev/fut08'
POINTER = PRIVATE / 'environment.json'
CREDENTIALS = PRIVATE / 'credentials.json'
LABEL = 'qsl.fut08'


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def write(path, value, exclusive=False):
    with path.open('x' if exclusive else 'w', encoding='utf-8', newline='\n') as output:
        output.write(json.dumps(value, ensure_ascii=False, indent=2) + '\n')


def read(path):
    return json.loads(path.read_text(encoding='utf-8'))


def identity(p):
    require(re.fullmatch(r'\d{8}t\d{6}z-[0-9a-f]{12}', p['runId']), 'Invalid FUT-08 run identity')
    stem = 'qsl-fut08-' + p['runId']
    require(p['base'] == BASE and p['container'] == p['volume'] == stem
            and p['databaseContainer'] == p['databaseVolume'] == stem + '-mysql'
            and p['network'] == stem + '-network' and p['haloImage'] == IMAGE
            and p['mysqlImage'] == MYSQL_IMAGE, 'FUT-08 resource identity differs from the recorded target')


def inspect(*args):
    return json.loads(docker(*args))[0]


def labelled(p, value):
    require((value or {}).get(LABEL) == p['runId'], 'Resource is not owned by this FUT-08 run')


def resources(p):
    identity(p)
    network = inspect('network', 'inspect', p['network'])
    labelled(p, network.get('Labels'))
    require(network['Name'] == p['network'] and not network['Internal'], 'Unexpected FUT-08 network')
    require({value['Name'] for value in (network.get('Containers') or {}).values()}
            <= {p['container'], p['databaseContainer']}, 'Unrecorded container is attached to FUT-08 network')
    for name in (p['volume'], p['databaseVolume']):
        volume = inspect('volume', 'inspect', name)
        labelled(p, volume.get('Labels'))
        require(volume['Name'] == name, 'Unexpected FUT-08 volume')


def container(p, database=False):
    name = p['databaseContainer'] if database else p['container']
    value = inspect('inspect', name)
    labelled(p, value['Config'].get('Labels'))
    host = value['HostConfig']
    expected_mount = (p['databaseVolume'], '/var/lib/mysql') if database else (p['volume'], '/root/.halo2')
    ports = {} if database else {'8090/tcp': [{'HostIp': '127.0.0.1', 'HostPort': '8096'}]}
    require(value['Name'] == '/' + name and value['Config']['Image'] == (MYSQL_IMAGE if database else IMAGE),
            'Unexpected FUT-08 container or image')
    require(host['Memory'] == host['MemorySwap'] == MEMORY
            and host['NanoCpus'] == (500_000_000 if database else 1_500_000_000)
            and not host['Privileged'] and (host['PortBindings'] or {}) == ports,
            'Unexpected FUT-08 resource limits or exposed ports')
    mounts = value['Mounts']
    require(len(mounts) == 1 and mounts[0]['Type'] == 'volume'
            and (mounts[0]['Name'], mounts[0]['Destination']) == expected_mount,
            'Unexpected FUT-08 data mount')
    require(set(value['NetworkSettings']['Networks']) == {p['network']}, 'Unexpected FUT-08 container network')
    if database:
        require(value['Config']['Cmd'] == MYSQL_ARGS
                and 'halodb' in value['NetworkSettings']['Networks'][p['network']]['Aliases'],
                'Unexpected FUT-08 MySQL configuration')
    else:
        env = value['Config']['Env']
        require('JVM_OPTS=' + JVM_OPTS in env
                and 'SPRING_R2DBC_URL=r2dbc:pool:mysql://halodb:3306/halo' in env
                and 'SPRING_SQL_INIT_PLATFORM=mysql' in env
                and value['Config']['Entrypoint'] == ['sh']
                and value['Config']['Cmd'] == ['-c', JAVA_ENTRYPOINT, '--halo.external-url=' + EXTERNAL],
                'Unexpected FUT-08 Halo configuration')
    require(value['State']['Running'], 'Recorded FUT-08 container is stopped; no automatic replacement is allowed')
    return value


def target():
    p = read(POINTER)
    resources(p)
    container(p, True)
    return p, container(p)


def database_ready(p):
    resources(p)
    for _ in range(180):
        container(p, True)
        try:
            version = docker('exec', p['databaseContainer'], 'sh', '-c',
                'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql --user=halo --host=127.0.0.1 --protocol=tcp '
                '--batch --raw --skip-column-names halo -e "SELECT VERSION()"')
            require(version == '8.4.13', 'Unexpected MySQL version')
            return
        except RuntimeError as error:
            if not any(code in str(error) for code in ('ERROR 2002 ', 'ERROR 2003 ')):
                raise
        time.sleep(1)
    raise TimeoutError('8096 MySQL readiness timed out')


class Client(NativeClient):
    """Reuse native login only; this transport cannot reach a legacy environment."""
    def __init__(self, user=None):
        self.run_id = target()[0]['runId']
        self.user = user
        if user:
            require(re.fullmatch(r'[a-z0-9-]+', user['name']), 'Invalid local cookie filename')
        self.jar = (http.cookiejar.LWPCookieJar(str(PRIVATE / (user['name'] + '.cookies')))
                    if user else http.cookiejar.CookieJar())
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.jar), NoRedirect())
        if user:
            self.login()

    def raw(self, method, path, data=None, media='application/json', timeout=120, accept='application/json'):
        p = read(POINTER)
        identity(p)
        require(p['runId'] == self.run_id, 'FUT-08 target changed during a session')
        require(path.startswith('/') and not path.startswith('//') and '\\' not in path, 'Expected a local API path')
        if method not in ('GET', 'HEAD'):
            target()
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


def health():
    client = Client()
    for _ in range(180):
        try:
            status, body = client.raw('GET', '/actuator/health/readiness', timeout=3)
            if status == 200 and isinstance(body, dict) and body.get('status') == 'UP':
                return
        except (urllib.error.URLError, TimeoutError, ConnectionError):
            pass
        time.sleep(1)
    raise TimeoutError('8096 Halo readiness timed out')


def ready(admin, version):
    _, info = target()
    boot = datetime.fromisoformat(info['State']['StartedAt'].replace('Z', '+00:00'))
    for _ in range(120):
        status, plugin = admin.raw('GET', PLUGIN)
        if status == 200:
            started = plugin.get('status', {}).get('lastStartTime')
            if (plugin['spec']['version'] == version and plugin['spec']['enabled']
                    and plugin.get('status', {}).get('phase') == 'STARTED' and started
                    and datetime.fromisoformat(started.replace('Z', '+00:00')) >= boot
                    and admin.raw('GET', API + '/instances')[0] == 200):
                return
        time.sleep(1)
    raise TimeoutError('8096 plugin startup and business API not ready')


def free_port():
    with socket.socket() as probe:
        require(probe.connect_ex(('127.0.0.1', 8096)) != 0,
                '8096 is occupied; no existing container will be stopped')


def setup():
    PRIVATE.mkdir(parents=True, exist_ok=True)
    if not POINTER.exists():
        require(not any(PRIVATE.iterdir()), '.dev/fut08 must be empty before the first setup')
        free_port()
        run_id = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ').lower() + '-' + secrets.token_hex(6)
        stem = 'qsl-fut08-' + run_id
        p = {'base': BASE, 'runId': run_id, 'container': stem, 'volume': stem,
             'databaseContainer': stem + '-mysql', 'databaseVolume': stem + '-mysql',
             'network': stem + '-network', 'haloImage': IMAGE, 'mysqlImage': MYSQL_IMAGE}
        identity(p)
        names = {stem, stem + '-mysql'}
        require(not names.intersection(docker('ps', '-a', '--format', '{{.Names}}').splitlines()), 'Container name collision')
        require(not names.intersection(docker('volume', 'ls', '--format', '{{.Name}}').splitlines()), 'Volume name collision')
        require(p['network'] not in docker('network', 'ls', '--format', '{{.Name}}').splitlines(), 'Network name collision')
        # Record ownership and secrets before creating anything; failures preserve resources for inspection.
        write(POINTER, p, exclusive=True)
        write(CREDENTIALS, {'admin': {'name': 'fut08-admin', 'password': 'Fut08!' + secrets.token_hex(20)}}, exclusive=True)
        password = secrets.token_hex(24)
        (PRIVATE / 'mysql.env').write_text('MYSQL_DATABASE=halo\nMYSQL_USER=halo\nMYSQL_PASSWORD=' + password
            + '\nMYSQL_ROOT_PASSWORD=' + secrets.token_hex(24) + '\n', encoding='utf-8', newline='\n')
        (PRIVATE / 'halo.env').write_text('SPRING_R2DBC_URL=r2dbc:pool:mysql://halodb:3306/halo\n'
            + 'SPRING_R2DBC_USERNAME=halo\nSPRING_R2DBC_PASSWORD=' + password
            + '\nSPRING_SQL_INIT_PLATFORM=mysql\n', encoding='utf-8', newline='\n')
        docker('network', 'create', '--label', LABEL + '=' + run_id, p['network'])
        for volume in (p['volume'], p['databaseVolume']):
            docker('volume', 'create', '--label', LABEL + '=' + run_id, volume)
        resources(p)
        docker('run', '-d', '--pull=never', '--name', p['databaseContainer'], '--label', LABEL + '=' + run_id,
               '--network', p['network'], '--network-alias', 'halodb', '--cpus', '0.5', '--memory', str(MEMORY),
               '--memory-swap', str(MEMORY), '--env-file', str(PRIVATE / 'mysql.env'),
               '-v', p['databaseVolume'] + ':/var/lib/mysql', MYSQL_IMAGE, *MYSQL_ARGS)
        database_ready(p)
        free_port()
        docker('run', '-d', '--pull=never', '--name', stem, '--label', LABEL + '=' + run_id,
               '--network', p['network'], '--cpus', '1.5', '--memory', str(MEMORY), '--memory-swap', str(MEMORY),
               '-p', '127.0.0.1:8096:8090', '--env-file', str(PRIVATE / 'halo.env'), '-e', 'JVM_OPTS=' + JVM_OPTS,
               '-v', p['volume'] + ':/root/.halo2', '--entrypoint', 'sh', IMAGE, '-c', JAVA_ENTRYPOINT,
               '--halo.external-url=' + EXTERNAL)
    p, _ = target()
    database_ready(p)
    health()
    credentials = read(CREDENTIALS)
    anonymous = Client()
    status, page = anonymous.raw('GET', '/system/setup', accept='text/html')
    if status == 200:
        data = {'username': credentials['admin']['name'], 'password': credentials['admin']['password'],
                'email': 'fut08-admin@example.invalid', 'siteTitle': 'QSL FUT-08 验证',
                'language': 'zh-CN', 'externalUrl': EXTERNAL}
        csrf = re.search(r'name="_csrf"[^>]*value="([^"]+)"', page)
        if csrf:
            data['_csrf'] = csrf.group(1)
        anonymous.call('POST', '/system/setup', urllib.parse.urlencode(data), expected=(200, 204),
                       media='application/x-www-form-urlencoded')
    else:
        require(status == 302, 'Unexpected native setup state')
    Client(credentials['admin'])
    print('PASS 8096 dedicated Halo/MySQL ready:', p['container'])


def artifact(path, probe=False):
    path = Path(path).resolve(strict=True)
    require(path.parent == (ROOT / 'build/libs').resolve(), 'Only a local build/libs jar is supported')
    if probe:
        require(path.name == 'qsl-management-3.0.0-rc.30-halo-test.jar', 'Only the dedicated rc.30 halo-test jar is allowed')
        ordinary, expected = artifact(ROOT / 'build/libs/qsl-management-3.0.0-rc.30.jar')
    else:
        match = re.fullmatch(r'qsl-management-(3\.0\.0(?:-[0-9A-Za-z][0-9A-Za-z.-]*)?)\.jar', path.name)
        require(match and not path.name.endswith(('-plain.jar', '-sources.jar', '-javadoc.jar', '-halo-test.jar')),
                'Expected an ordinary QSL 3.0.0 plugin jar')
        expected = match.group(1)
    with zipfile.ZipFile(path) as archive:
        descriptor = archive.read('plugin.yaml').decode('utf-8')
        if probe:
            with zipfile.ZipFile(ordinary) as main:
                require(descriptor == main.read('plugin.yaml').decode('utf-8'), 'Probe descriptor differs from the ordinary jar')
            require('com/bi1kbu/qsl/card/M1StockProbeEndpoint.class' in archive.namelist()
                    and 'com.bi1kbu.qsl.card.M1StockProbeEndpoint' in
                    archive.read('META-INF/plugin-components.idx').decode('utf-8').splitlines(),
                    'Required stock probe or component registration is missing')
        else:
            require(not any('probe' in name.lower() for name in archive.namelist()), 'Test probe jar prohibited')
        version = re.search(r'(?m)^  version:\s*["\']?([^\s"\']+)', descriptor)
        require(re.search(r'(?m)^  name:\s*["\']?qsl-management["\']?\s*$' , descriptor)
                and version and version.group(1) == expected, 'Plugin descriptor or version mismatch')
    return path, expected


def install(path, probe=False):
    jar, version = artifact(path, probe)
    p, _ = target()
    health()
    admin = Client(read(CREDENTIALS)['admin'])
    status, _ = admin.raw('GET', PLUGIN)
    require(status in (200, 404), 'Plugin lookup failed')
    boundary = 'fut08-' + secrets.token_hex(16)
    body = (f'--{boundary}\r\nContent-Disposition: form-data; name="source"\r\n\r\nFILE\r\n'
            f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{jar.name}"\r\n'
            'Content-Type: application/java-archive\r\n\r\n').encode('utf-8')
    jar_bytes = jar.read_bytes()
    body += jar_bytes + f'\r\n--{boundary}--\r\n'.encode('ascii')
    action = '/plugins/qsl-management/upgrade' if status == 200 else '/plugins/install'
    admin.call('POST', CONSOLE + action, body, expected=(200, 201), media='multipart/form-data; boundary=' + boundary)
    plugin = admin.call('GET', PLUGIN)
    if not plugin['spec']['enabled']:
        admin.call('PUT', CONSOLE + '/plugins/qsl-management/plugin-state', {'enable': True})
    # Wait for the upgrade to settle before testing a separate process restart.
    ready(admin, version)
    target()
    docker('restart', '-t', '30', p['container'])
    health()
    ready(Client(read(CREDENTIALS)['admin']), version)
    p.update(version=version, probe=probe, artifactSha256=hashlib.sha256(jar_bytes).hexdigest())
    write(POINTER, p)
    print('PASS 8096 ' + ('stock probe' if probe else 'ordinary plugin') + ' installed and restarted:', version)


def readiness():
    p, _ = target()
    database_ready(p)
    health()
    admin = Client(read(CREDENTIALS)['admin'])
    if 'version' in p:
        ready(admin, p['version'])
    label = 'stock probe' if p.get('probe') else 'ordinary plugin'
    print('PASS 8096 Halo/MySQL' + (' and ' + label + ' ready' if 'version' in p else ' ready; no plugin installed by this script'))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=['setup', 'install', 'install-probe', 'readiness'])
    parser.add_argument('jar', nargs='?')
    args = parser.parse_args()
    if (args.mode in ('install', 'install-probe')) != bool(args.jar):
        parser.error('install/install-probe requires exactly one jar; other modes accept no jar')
    if args.mode == 'setup':
        setup()
    elif args.mode in ('install', 'install-probe'):
        install(args.jar, probe=args.mode == 'install-probe')
    else:
        readiness()
