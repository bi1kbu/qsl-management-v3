"""Create and verify the localhost:8097 empty restore target; never restore or delete data."""

import argparse
from datetime import datetime, timezone
import hashlib
import http.cookiejar
import ipaddress
import json
import re
import secrets
import socket
import subprocess
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

from m0_smoke import ROOT, NoRedirect
from m7_03_env import Client as NativeClient, MYSQL_IMAGE, MYSQL_ARGS, MEMORY, JVM_OPTS

BASE = 'http://127.0.0.1:8097'
EXTERNAL = BASE
PRIVATE = ROOT / '.dev/fut07-restore'
POINTER = PRIVATE / 'environment.json'
CREDENTIALS = PRIVATE / 'credentials.json'
LABEL = 'qsl.fut07-restore'
HALO_IMAGE = 'halohub/halo:2.27.2@sha256:a804c41779c9ee8b19465dda57081d58ae0bc4d3e49bece7f50cf42cf0366958'
PROXY_IMAGE = 'openresty/openresty@sha256:3a393a758874953d9cfb917e06b5219d262867d7e95f89e531be8a286523f5f9'
HALO_ENTRYPOINT = ['sh', '-c', 'exec java ${JVM_OPTS} -XX:SharedArchiveFile=application.jsa -jar application.jar "$@"', '--']
SYSCTLS = {'net.ipv6.conf.all.disable_ipv6': '1', 'net.ipv6.conf.default.disable_ipv6': '1'}


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def read(path):
    return json.loads(path.read_text(encoding='utf-8'))


def write(path, value, exclusive=False):
    with path.open('x' if exclusive else 'w', encoding='utf-8', newline='\n') as output:
        output.write(json.dumps(value, ensure_ascii=False, indent=2) + '\n')


def event(action, **details):
    PRIVATE.mkdir(parents=True, exist_ok=True)
    entry = {'time': datetime.now(timezone.utc).isoformat(), 'action': action, **details}
    with (PRIVATE / 'steps.jsonl').open('a', encoding='utf-8', newline='\n') as output:
        output.write(json.dumps(entry, ensure_ascii=False) + '\n')
    print(action, flush=True)


def docker(*args):
    result = subprocess.run(['docker', *args], capture_output=True, timeout=120)
    if result.returncode:
        # Arguments can contain environment values; never print them or arbitrary container output.
        raise RuntimeError('Docker ' + args[0] + ' failed: ' + result.stderr.decode('utf-8').strip())
    return result.stdout.decode('utf-8').strip()


def inspect(*args):
    return json.loads(docker(*args))[0]


def identity(p):
    require(re.fullmatch(r'\d{8}t\d{6}z-[0-9a-f]{12}', p['runId']), 'Invalid run identity')
    stem = 'qsl-fut07-' + p['runId']
    expected = {'base': BASE, 'container': stem, 'volume': stem,
                'databaseContainer': stem + '-mysql', 'databaseVolume': stem + '-mysql',
                'network': stem + '-isolated', 'ingressNetwork': stem + '-ingress',
                'proxyContainer': stem + '-proxy', 'probeContainer': stem + '-probe',
                'haloImage': HALO_IMAGE, 'mysqlImage': MYSQL_IMAGE, 'proxyImage': PROXY_IMAGE}
    require(all(p.get(k) == v for k, v in expected.items()), 'Recorded resource identity differs')
    backend, ingress = ipaddress.ip_network(p['subnet']), ipaddress.ip_network(p['ingressSubnet'])
    require(not backend.overlaps(ingress), 'Recorded subnets overlap')
    require(p['haloIp'] == str(backend[10]) and p['databaseIp'] == str(backend[11])
            and p['proxyInternalIp'] == str(backend[12]) and p['proxyIngressIp'] == str(ingress[10]),
            'Recorded addresses differ')


def labelled(p, labels):
    require((labels or {}).get(LABEL) == p['runId'], 'Resource label does not match this run')


def owned(p, kind, name):
    identity(p)
    value = inspect(kind, 'inspect', name) if kind != 'container' else inspect('inspect', name)
    labelled(p, value['Config']['Labels'] if kind == 'container' else value.get('Labels'))
    require(value['Name'].lstrip('/') == name, 'Resource name differs')
    require(p['resourceIds'].get(kind + ':' + name) == value.get('Id', value.get('Name')), 'Resource ID differs')
    return value


def record_resource(p, kind, name, resource_id):
    p['resourceIds'][kind + ':' + name] = resource_id
    write(POINTER, p)
    owned(p, kind, name)
    event('created-' + kind, name=name, id=resource_id)


def resources(p):
    identity(p)
    allowed = {p['container'], p['databaseContainer'], p['proxyContainer'], p['container'] + '-discovery'}
    for key, subnet in [('network', 'subnet'), ('ingressNetwork', 'ingressSubnet')]:
        value = owned(p, 'network', p[key])
        require(value['Driver'] == 'bridge' and not value['EnableIPv6'], 'Unexpected network driver or IPv6')
        require(value['Internal'] == (key == 'network'), 'Unexpected internal network flag')
        require(value['IPAM']['Config'][0]['Subnet'] == p[subnet], 'Unexpected network subnet')
        require({v['Name'] for v in value.get('Containers', {}).values()} <= allowed, 'Unrecorded network attachment')
        if key == 'network':
            require(value['Options'].get('com.docker.network.bridge.gateway_mode_ipv4') == 'isolated',
                    'Isolated gateway mode missing')
    for key in ('volume', 'databaseVolume'):
        owned(p, 'volume', p[key])


def container(p, role='halo'):
    key = {'halo': 'container', 'mysql': 'databaseContainer', 'proxy': 'proxyContainer'}[role]
    value = owned(p, 'container', p[key])
    host, config = value['HostConfig'], value['Config']
    expected_image = {'halo': HALO_IMAGE, 'mysql': MYSQL_IMAGE, 'proxy': PROXY_IMAGE}[role]
    expected_ports = {'8080/tcp': [{'HostIp': '127.0.0.1', 'HostPort': '8097'}]} if role == 'proxy' else {}
    require(config['Image'] == expected_image and value['Image'] == p['imageIds'][role], 'Container image differs')
    require(not host['Privileged'] and 'NET_RAW' in {v.removeprefix('CAP_') for v in host['CapDrop']}
            and not host['CapAdd'], 'Unexpected capabilities')
    require(host['Dns'] == ['127.0.0.1'] and all(host['Sysctls'].get(k) == v for k, v in SYSCTLS.items()),
            'DNS or IPv6 policy differs')
    require((host['PortBindings'] or {}) == expected_ports, 'Unexpected port publishing request')
    require(host['RestartPolicy']['Name'] == 'no', 'Unexpected restart policy')
    expected_networks = {p['network'], p['ingressNetwork']} if role == 'proxy' else {p['network']}
    require(set(value['NetworkSettings']['Networks']) == expected_networks, 'Unexpected attached network')
    addresses = {p['network']: p[{'halo': 'haloIp', 'mysql': 'databaseIp', 'proxy': 'proxyInternalIp'}[role]]}
    if role == 'proxy':
        addresses[p['ingressNetwork']] = p['proxyIngressIp']
    require(all(value['NetworkSettings']['Networks'][n]['IPAddress'] == a for n, a in addresses.items()),
            'Unexpected container address')
    mounts = value['Mounts']
    if role in ('halo', 'mysql'):
        require(host['Memory'] == host['MemorySwap'] == MEMORY
                and host['NanoCpus'] == (1_500_000_000 if role == 'halo' else 500_000_000), 'Resource limits differ')
        volume, destination = (p['volume'], '/root/.halo2') if role == 'halo' else (p['databaseVolume'], '/var/lib/mysql')
        require(len(mounts) == 1 and mounts[0]['Type'] == 'volume' and mounts[0]['Name'] == volume
                and mounts[0]['Destination'] == destination, 'Unexpected data mounts')
        require(not any(value['NetworkSettings']['Ports'].values()), 'Data container has a published port')
    else:
        require(host['Sysctls'].get('net.ipv4.ip_forward') == '0', 'Proxy IP forwarding enabled')
        require(len(mounts) == 1 and mounts[0]['Type'] == 'bind' and not mounts[0]['RW']
                and mounts[0]['Destination'] == '/etc/nginx/fut07.conf', 'Unexpected proxy mount')
        require(value['NetworkSettings']['Ports'].get('8080/tcp') == expected_ports['8080/tcp'],
                'Localhost published port is not active')
        require(hashlib.sha256((PRIVATE / 'nginx.conf').read_bytes()).hexdigest() == p['proxyConfigSha256'],
                'Proxy configuration changed')
    if role == 'halo':
        require(config['Entrypoint'] == HALO_ENTRYPOINT and config['Cmd'] == ['--halo.external-url=' + EXTERNAL],
                'Official Halo entrypoint differs')
        require(all(v in config['Env'] for v in ['JVM_OPTS=' + JVM_OPTS,
            'SPRING_CONFIG_LOCATION=optional:classpath:/', 'SPRING_SQL_INIT_PLATFORM=mysql',
            'SPRING_R2DBC_URL=r2dbc:pool:mysql://' + p['databaseIp'] + ':3306/halo']), 'Halo launch policy differs')
    elif role == 'mysql':
        require(config['Cmd'] == MYSQL_ARGS, 'MySQL arguments differ')
    require(value['State']['Running'], 'Recorded container is not running; no replacement is automatic')
    return value


def target():
    p = read(POINTER)
    resources(p)
    container(p, 'mysql')
    container(p, 'proxy')
    return p, container(p)


class Client(NativeClient):
    """Native Halo login with a fixed localhost-only transport and identity checks."""
    def __init__(self, user=None):
        self.run_id = target()[0]['runId']
        self.user = user
        if user:
            require(re.fullmatch(r'[a-z0-9-]+', user['name']), 'Invalid cookie filename')
        self.jar = (http.cookiejar.LWPCookieJar(str(PRIVATE / (user['name'] + '.cookies')))
                    if user else http.cookiejar.CookieJar())
        self.opener = urllib.request.build_opener(urllib.request.ProxyHandler({}),
            urllib.request.HTTPCookieProcessor(self.jar), NoRedirect())
        if user:
            self.login()

    def raw(self, method, path, data=None, media='application/json', timeout=120, accept='application/json'):
        p = read(POINTER)
        identity(p)
        require(p['runId'] == self.run_id, 'Target changed during this session')
        require(path.startswith('/') and not path.startswith('//') and '\\' not in path, 'Expected local API path')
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


def free_port():
    with socket.socket() as probe:
        require(probe.connect_ex(('127.0.0.1', 8097)) != 0, '8097 is occupied; existing resources will not be changed')


def choose_subnets():
    ids = docker('network', 'ls', '-q').splitlines()
    current = json.loads(docker('network', 'inspect', *ids))
    used = [ipaddress.ip_network(c['Subnet']) for n in current for c in (n.get('IPAM', {}).get('Config') or []) if 'Subnet' in c]
    candidates = [ipaddress.ip_network(f'172.{second}.{i}.0/24')
                  for second in range(16, 32) for i in range(160, 240)]
    selected = [n for n in candidates if not any(n.overlaps(other) for other in used if other.version == 4)][:2]
    require(len(selected) == 2, 'No unallocated test subnet found')
    return selected, [{'name': n['Name'], 'ipam': n.get('IPAM', {}).get('Config', [])} for n in current]


def run_flags(p, name):
    flags = ['run', '-d', '--pull=never', '--name', name, '--label', LABEL + '=' + p['runId'],
             '--dns', '127.0.0.1', '--cap-drop', 'NET_RAW', '--security-opt', 'no-new-privileges=true']
    for key, value in SYSCTLS.items():
        flags += ['--sysctl', key + '=' + value]
    return flags


def setup():
    require(not POINTER.exists(), 'Environment already recorded; use verify or initialize, not setup')
    PRIVATE.mkdir(parents=True, exist_ok=True)
    require(all(path.name == 'steps.jsonl' for path in PRIVATE.iterdir()),
            'Private directory contains configuration; preserve it for inspection')
    free_port()
    subnets, inventory = choose_subnets()
    run_id = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ').lower() + '-' + secrets.token_hex(6)
    stem = 'qsl-fut07-' + run_id
    p = {'base': BASE, 'runId': run_id, 'container': stem, 'volume': stem,
         'databaseContainer': stem + '-mysql', 'databaseVolume': stem + '-mysql',
         'network': stem + '-isolated', 'ingressNetwork': stem + '-ingress',
         'proxyContainer': stem + '-proxy', 'probeContainer': stem + '-probe',
         'haloImage': HALO_IMAGE, 'mysqlImage': MYSQL_IMAGE, 'proxyImage': PROXY_IMAGE,
         'subnet': str(subnets[0]), 'ingressSubnet': str(subnets[1]),
         'haloIp': str(subnets[0][10]), 'databaseIp': str(subnets[0][11]),
         'proxyInternalIp': str(subnets[0][12]), 'proxyIngressIp': str(subnets[1][10]),
         'resourceIds': {}, 'imageIds': {}}
    for role, image in [('halo', HALO_IMAGE), ('mysql', MYSQL_IMAGE), ('proxy', PROXY_IMAGE)]:
        info = inspect('image', 'inspect', image)
        p['imageIds'][role] = info['Id']
    identity(p)
    write(POINTER, p, exclusive=True)
    write(PRIVATE / 'initial-network-inventory.json', inventory, exclusive=True)
    write(PRIVATE / 'docker-version.json', json.loads(docker('version', '--format', '{{json .}}')), exclusive=True)
    event('planned-empty-environment', runId=run_id, productionBackupMounted=False)
    password = secrets.token_hex(24)
    (PRIVATE / 'mysql.env').write_text('MYSQL_DATABASE=halo\nMYSQL_USER=halo\nMYSQL_PASSWORD=' + password
        + '\nMYSQL_ROOT_PASSWORD=' + secrets.token_hex(24) + '\n', encoding='utf-8', newline='\n')
    (PRIVATE / 'halo.env').write_text('SPRING_R2DBC_URL=r2dbc:pool:mysql://' + p['databaseIp']
        + ':3306/halo\nSPRING_R2DBC_USERNAME=halo\nSPRING_R2DBC_PASSWORD=' + password
        + '\nSPRING_SQL_INIT_PLATFORM=mysql\nSPRING_CONFIG_LOCATION=optional:classpath:/\nJVM_OPTS=' + JVM_OPTS + '\n',
        encoding='utf-8', newline='\n')
    config = f'''worker_processes 1;
events {{ worker_connections 128; }}
http {{
    access_log /dev/stdout;
    error_log /dev/stderr warn;
    server {{
        listen {p['proxyIngressIp']}:8080;
        client_max_body_size 512m;
        location / {{
            proxy_pass http://{p['haloIp']}:8090;
            proxy_http_version 1.1;
            proxy_set_header Host 127.0.0.1:8097;
            proxy_set_header X-Forwarded-Proto http;
            proxy_set_header X-Forwarded-For $remote_addr;
            proxy_set_header X-Real-IP $remote_addr;
            proxy_set_header Forwarded "";
            proxy_set_header Connection "";
            proxy_read_timeout 1800s;
        }}
    }}
    server {{ listen {p['proxyIngressIp']}:18080; access_log /tmp/fut07-sentinel.log; return 200 "fut07-ingress-sentinel\\n"; }}
}}
'''
    (PRIVATE / 'nginx.conf').write_text(config, encoding='utf-8', newline='\n')
    p['proxyConfigSha256'] = hashlib.sha256(config.encode('utf-8')).hexdigest()
    write(POINTER, p)
    for key, subnet in [('network', 'subnet'), ('ingressNetwork', 'ingressSubnet')]:
        args = ['network', 'create', '--driver', 'bridge', '--ipv6=false', '--subnet', p[subnet], '--label', LABEL + '=' + run_id]
        if key == 'network':
            args += ['--internal', '-o', 'com.docker.network.bridge.gateway_mode_ipv4=isolated']
        record_resource(p, 'network', p[key], docker(*args, p[key]))
    for key in ('volume', 'databaseVolume'):
        record_resource(p, 'volume', p[key], docker('volume', 'create', '--label', LABEL + '=' + run_id, p[key]))
    resources(p)
    db_args = run_flags(p, p['databaseContainer']) + ['--network', p['network'], '--ip', p['databaseIp'],
        '--cpus', '0.5', '--memory', str(MEMORY), '--memory-swap', str(MEMORY),
        '--env-file', str(PRIVATE / 'mysql.env'), '-v', p['databaseVolume'] + ':/var/lib/mysql', MYSQL_IMAGE, *MYSQL_ARGS]
    record_resource(p, 'container', p['databaseContainer'], docker(*db_args))
    continue_setup(p)


def continue_setup(p):
    resources(p)
    wait_database(p)
    halo_args = run_flags(p, p['container']) + ['--network', p['network'], '--ip', p['haloIp'],
        '--cpus', '1.5', '--memory', str(MEMORY), '--memory-swap', str(MEMORY),
        '--env-file', str(PRIVATE / 'halo.env'), '-v', p['volume'] + ':/root/.halo2',
        HALO_IMAGE, '--halo.external-url=' + EXTERNAL]
    if 'container:' + p['container'] not in p['resourceIds']:
        event('starting-recorded-halo', name=p['container'])
        record_resource(p, 'container', p['container'], docker(*halo_args))
    else:
        container(p)
    proxy_args = run_flags(p, p['proxyContainer']) + ['--network',
        'name=' + p['ingressNetwork'] + ',ip=' + p['proxyIngressIp'] + ',gw-priority=1',
        '--network', 'name=' + p['network'] + ',ip=' + p['proxyInternalIp'],
        '--sysctl', 'net.ipv4.ip_forward=0', '--cpus', '0.25', '--memory', '134217728', '--memory-swap', '134217728',
        '-p', '127.0.0.1:8097:8080', '--mount', 'type=bind,source=' + str(PRIVATE / 'nginx.conf')
        + ',target=/etc/nginx/fut07.conf,readonly', PROXY_IMAGE, '/usr/bin/openresty', '-c', '/etc/nginx/fut07.conf', '-g', 'daemon off;']
    if 'container:' + p['proxyContainer'] not in p['resourceIds']:
        free_port()
        event('starting-recorded-proxy', name=p['proxyContainer'])
        record_resource(p, 'container', p['proxyContainer'], docker(*proxy_args))
    else:
        container(p, 'proxy')
    wait_health()
    event('empty-halo-ready')


def wait_database(p):
    for _ in range(180):
        container(p, 'mysql')
        try:
            version = docker('exec', p['databaseContainer'], 'sh', '-c',
                'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql --user=halo --host=127.0.0.1 --protocol=tcp '
                '--batch --raw --skip-column-names halo -e "SELECT VERSION()"')
            require(version == '8.4.13', 'Unexpected MySQL version')
            event('mysql-ready', version=version)
            return
        except RuntimeError as error:
            if not any(code in str(error) for code in ('ERROR 2002 ', 'ERROR 2003 ')):
                raise
        time.sleep(1)
    raise TimeoutError('MySQL readiness timed out')


def wait_health():
    client = Client()
    for attempt in range(180):
        try:
            status, value = client.raw('GET', '/actuator/health/readiness', timeout=3)
            if status == 200 and value.get('status') == 'UP':
                return
        except (urllib.error.URLError, TimeoutError, ConnectionError):
            pass
        if attempt and attempt % 30 == 0:
            event('waiting-halo-readiness', seconds=attempt)
        time.sleep(1)
    raise TimeoutError('Halo readiness timed out')


def initialize():
    target()
    wait_health()
    if not CREDENTIALS.exists():
        write(CREDENTIALS, {'admin': {'name': 'fut07-admin', 'password': 'Fut07!' + secrets.token_hex(20)}}, exclusive=True)
    admin = read(CREDENTIALS)['admin']
    client = Client()
    status, page = client.raw('GET', '/system/setup', accept='text/html')
    if status == 200:
        csrf = re.search(r'name="_csrf"[^>]*value="([^"]+)"', page)
        require(csrf, 'Setup CSRF token missing')
        data = {'username': admin['name'], 'password': admin['password'], 'email': 'fut07-admin@example.invalid',
                'siteTitle': 'QSL FUT-07 隔离恢复副本', 'language': 'zh-CN', 'externalUrl': EXTERNAL, '_csrf': csrf.group(1)}
        client.call('POST', '/system/setup', urllib.parse.urlencode(data), expected=(200, 204),
                    media='application/x-www-form-urlencoded')
        event('initialized-empty-halo')
    else:
        require(status == 302, 'Unexpected setup response')
    Client(admin)
    event('native-admin-login-passed')


PROBE_JAVA = r'''import java.net.*;
import java.nio.file.*;
import java.util.*;
public class NetworkProbe {
 public static void main(String[] a) throws Exception {
  if (a[0].equals("desktop")) { for (String n : new String[]{"host.docker.internal","gateway.docker.internal"})
   for (InetAddress x : InetAddress.getAllByName(n)) System.out.println(n+"="+x.getHostAddress()); return; }
  if (a[0].equals("resolve")) { for (InetAddress x : InetAddress.getAllByName(a[1])) System.out.println(x.getHostAddress()); return; }
  if (a[0].equals("routes")) { System.out.print(Files.readString(Path.of("/proc/net/route"))); return; }
  if (a[0].equals("dns")) {
   byte[] name = new byte[]{5, 'f','u','t','0','7',7,'i','n','v','a','l','i','d',0};
   byte[] q = new byte[12 + name.length + 4]; q[0]=12; q[1]=34; q[2]=1; q[5]=1;
   System.arraycopy(name,0,q,12,name.length); q[q.length-3]=1; q[q.length-1]=1;
   try (DatagramSocket s=new DatagramSocket()) { s.setSoTimeout(2000); s.send(new DatagramPacket(q,q.length,InetAddress.getByName("127.0.0.11"),53));
    byte[] b=new byte[512]; DatagramPacket p=new DatagramPacket(b,b.length); s.receive(p); System.out.println("RCODE="+(b[3]&15)); }
   catch (SocketTimeoutException e) { System.out.println("TIMEOUT"); } return;
  }
  try (Socket s=new Socket()) { s.connect(new InetSocketAddress(a[1],Integer.parseInt(a[2])),1500); System.out.println("CONNECTED"); }
  catch (java.io.IOException e) { System.out.println("BLOCKED:"+e.getClass().getSimpleName()+":"+e.getMessage()); }
 }
}
'''


def probe(p, *args):
    container(p)
    return docker('exec', p['container'], 'java', '-cp', '/tmp/fut07-probe', 'NetworkProbe', *args)


def verify():
    p, halo = target()
    wait_health()
    folder = PRIVATE / 'probe'
    folder.mkdir(exist_ok=True)
    (folder / 'NetworkProbe.java').write_text(PROBE_JAVA, encoding='utf-8', newline='\n')
    result = subprocess.run(['javac', '--release', '17', '-d', str(folder), str(folder / 'NetworkProbe.java')],
                            capture_output=True, timeout=30)
    require(result.returncode == 0, 'Network probe compilation failed')
    container(p)
    docker('exec', p['container'], 'mkdir', '-p', '/tmp/fut07-probe')
    docker('cp', str(folder / 'NetworkProbe.class'), p['container'] + ':/tmp/fut07-probe/NetworkProbe.class')
    restoration = read(PRIVATE / 'native-restore.json') if (PRIVATE / 'native-restore.json').exists() else None
    if restoration:
        require(restoration['runId'] == p['runId'], 'Restoration record belongs to a different environment')
    results = {'runId': p['runId'], 'recordedAt': datetime.now(timezone.utc).isoformat(),
               'haloContainerId': halo['Id'], 'haloStartedAt': halo['State']['StartedAt'],
               'stage': 'post-restore-attempt' if restoration else 'empty-pre-restore',
               'restoreState': restoration['state'] if restoration else None,
               'productionBackupMounted': False}
    routes = probe(p, 'routes')
    results['haloRoutes'] = routes
    require(not any(line.split()[1] == '00000000' for line in routes.splitlines()[1:] if line.split()), 'Halo has a default route')
    db_routes = docker('exec', p['databaseContainer'], 'cat', '/proc/net/route')
    results['mysqlRoutes'] = db_routes
    require(not any(line.split()[1] == '00000000' for line in db_routes.splitlines()[1:] if line.split()), 'MySQL has a default route')
    results['databaseReachability'] = probe(p, 'connect', p['databaseIp'], '3306')
    require(results['databaseReachability'] == 'CONNECTED', 'Halo cannot reach MySQL')
    for label, address, port in [('ingress-sentinel', p['proxyIngressIp'], 18080),
                                  ('proxy-backend-listener', p['proxyInternalIp'], 8080),
                                  ('isolated-bridge', str(ipaddress.ip_network(p['subnet'])[1]), 18080),
                                  ('off-subnet-documentation-address', '192.0.2.1', 443)]:
        results[label] = probe(p, 'connect', address, str(port))
        require(results[label].startswith('BLOCKED:'), 'Unexpected connectivity: ' + label)
    results['embeddedDnsExternalName'] = probe(p, 'dns')
    require(results['embeddedDnsExternalName'] in ('RCODE=2', 'TIMEOUT'), 'Unexpected external DNS resolution')
    # One labelled helper shares only the proxy namespace, contains no restored data, and remains recorded on failure.
    helper_args = ['run', '-d', '--pull=never', '--name', p['probeContainer'], '--label', LABEL + '=' + p['runId'],
        '--network', 'container:' + p['proxyContainer'], '--cap-drop', 'ALL', '--entrypoint', 'sh',
        '--mount', 'type=bind,source=' + str(folder) + ',target=/probe,readonly', HALO_IMAGE, '-c', 'sleep 600']
    if 'container:' + p['probeContainer'] not in p['resourceIds']:
        require(p['probeContainer'] not in docker('ps', '-a', '--format', '{{.Names}}').splitlines(), 'Probe name collision')
        record_resource(p, 'container', p['probeContainer'], docker(*helper_args))
    else:
        helper = owned(p, 'container', p['probeContainer'])
        if not helper['State']['Running']:
            docker('start', p['probeContainer'])
    def ingress_probe(*args):
        helper = owned(p, 'container', p['probeContainer'])
        require(helper['HostConfig']['NetworkMode'] == 'container:' + p['resourceIds']['container:' + p['proxyContainer']],
                'Probe is not sharing the recorded proxy namespace')
        return docker('exec', p['probeContainer'], 'java', '-cp', '/probe', 'NetworkProbe', *args)
    results['sentinelPositiveControl'] = ingress_probe('connect', p['proxyIngressIp'], '18080')
    require(results['sentinelPositiveControl'] == 'CONNECTED', 'Ingress sentinel positive control failed')
    discovery = p['container'] + '-discovery'
    if 'container:' + discovery not in p['resourceIds']:
        require(discovery not in docker('ps', '-a', '--format', '{{.Names}}').splitlines(), 'Discovery name collision')
        discovery_id = docker('create', '--pull=never', '--name', discovery, '--label', LABEL + '=' + p['runId'],
            '--network', p['ingressNetwork'], '--cap-drop', 'ALL', '--entrypoint', 'java',
            '--mount', 'type=bind,source=' + str(folder) + ',target=/probe,readonly',
            HALO_IMAGE, '-cp', '/probe', 'NetworkProbe', 'desktop')
        record_resource(p, 'container', discovery, discovery_id)
        desktop_output = docker('start', '--attach', discovery)
    else:
        discovery_info = owned(p, 'container', discovery)
        require(discovery_info['State']['Status'] == 'exited' and discovery_info['State']['ExitCode'] == 0,
                'Desktop discovery probe did not exit successfully')
        desktop_output = docker('logs', discovery)
    host_addresses = [row.split('=', 1)[1] for row in desktop_output.splitlines() if row.startswith('host.docker.internal=')]
    gateway_addresses = [row.split('=', 1)[1] for row in desktop_output.splitlines() if row.startswith('gateway.docker.internal=')]
    require(host_addresses and gateway_addresses, 'Desktop addresses were not discovered')
    results['desktopHostAddresses'] = host_addresses
    results['desktopGatewayAddresses'] = gateway_addresses
    with socket.socket() as listener:
        listener.bind(('0.0.0.0', 0))
        listener.listen(10)
        listener.settimeout(0.2)
        port = listener.getsockname()[1]
        received, done = [], threading.Event()
        def accept_connections():
            while not done.is_set():
                try:
                    connection, address = listener.accept()
                    received.append(address[0])
                    connection.close()
                except socket.timeout:
                    continue
        worker = threading.Thread(target=accept_connections, daemon=True)
        worker.start()
        try:
            host_ip = next(a for a in host_addresses if ipaddress.ip_address(a).version == 4)
            results['hostPositiveControl'] = ingress_probe('connect', host_ip, str(port))
            require(results['hostPositiveControl'] == 'CONNECTED', 'Windows sentinel positive control failed')
            for address in set(host_addresses + gateway_addresses):
                if ipaddress.ip_address(address).version == 4:
                    results['blockedHost-' + address] = probe(p, 'connect', address, str(port))
                    require(results['blockedHost-' + address].startswith('BLOCKED:'), 'Halo reached the host sentinel')
            time.sleep(0.3)
            require(len(received) == 1, 'Unexpected host sentinel connection count')
            results['hostSentinelAccepted'] = len(received)
        finally:
            done.set()
            worker.join(timeout=2)
    nginx = docker('exec', p['proxyContainer'], '/usr/bin/openresty', '-T', '-c', '/etc/nginx/fut07.conf')
    results['proxyConfigSha256'] = p['proxyConfigSha256']
    require('proxy_pass http://' + p['haloIp'] + ':8090;' in nginx and 'resolver ' not in nginx
            and 'lua' not in nginx and 'include ' not in nginx, 'Unexpected forwarding configuration')
    sentinel_before = docker('exec', p['proxyContainer'], 'cat', '/tmp/fut07-sentinel.log')
    http_checks = {}
    for label, request_line, host in [
        ('connect', 'CONNECT ' + p['proxyIngressIp'] + ':18080 HTTP/1.1', p['proxyIngressIp']),
        ('absolute-url', 'GET http://' + p['proxyIngressIp'] + ':18080/fut07-forward-probe HTTP/1.1', p['proxyIngressIp']),
        ('host-header', 'GET /fut07-forward-probe HTTP/1.1', p['proxyIngressIp'] + ':18080')]:
        with socket.create_connection(('127.0.0.1', 8097), timeout=3) as connection:
            connection.settimeout(5)
            connection.sendall((request_line + '\r\nHost: ' + host + '\r\nConnection: close\r\n\r\n').encode('ascii'))
            response = connection.recv(16384)
            require(response.startswith(b'HTTP/') and b'fut07-ingress-sentinel' not in response,
                    'Proxy forwarded a request to the controlled sentinel')
            http_checks[label] = response.split(b'\r\n', 1)[0].decode('ascii')
    require(docker('exec', p['proxyContainer'], 'cat', '/tmp/fut07-sentinel.log') == sentinel_before,
            'Proxy sentinel received an unexpected HTTP request')
    results['proxyForwardingRejection'] = http_checks
    results['readiness'] = Client().call('GET', '/actuator/health/readiness')
    results['passed'] = True
    results['limitations'] = ['Browser external resources are outside container isolation.',
        'Proxy namespace retains outbound networking; the only proxy upstream is the fixed isolated Halo IP.',
        'No SMTP endpoint contacted. Probe helper will exit after 600 seconds and is retained for inspection.']
    write(PRIVATE / 'isolation-report.json', results)
    event('network-isolation-verified', checks=len(results), stage=results['stage'])


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=['setup', 'resume', 'verify', 'initialize', 'status'])
    action = parser.parse_args().action
    try:
        if action == 'setup':
            setup()
        elif action == 'resume':
            continue_setup(read(POINTER))
        elif action == 'verify':
            verify()
        elif action == 'initialize':
            initialize()
        else:
            p, _ = target()
            print(json.dumps({'base': BASE, 'runId': p['runId'], 'container': p['container']}, ensure_ascii=False))
    except Exception as error:
        event('failed-' + action, errorType=type(error).__name__, message=str(error))
        raise
