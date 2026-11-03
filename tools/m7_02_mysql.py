"""MySQL adapter for the explicitly selected M7-02 low-resource test profile."""

from datetime import datetime, timezone
import hashlib
import json
import secrets
import socket
import time

from m0_recovery import IMAGE, JAVA_ENTRYPOINT, ROOT, docker
from m6_05_recovery import write
from m7_02_env import MYSQL_MEMORY, MYSQL_PROFILE

MYSQL_TAG = 'registry-1.docker.io/library/mysql:8.4'
MYSQL_ARGS = ['--character-set-server=utf8mb4', '--collation-server=utf8mb4_bin',
              '--max-connections=30', '--innodb-buffer-pool-size=134217728']


def validate_database(p, halo=None):
    from m7_02_env import LABEL
    assert p['databaseContainer'] == p['container'] + '-mysql'
    assert p['databaseVolume'] == p['databaseContainer']
    assert p['network'] == p['container'] + '-network'
    db = json.loads(docker('inspect', p['databaseContainer']))[0]
    assert db['Config']['Image'] == p['mysqlImage'] and '@sha256:' in p['mysqlImage']
    assert db['Config']['Labels'][LABEL] == p['runId']
    assert db['HostConfig']['Memory'] == db['HostConfig']['MemorySwap'] == MYSQL_MEMORY
    assert db['HostConfig']['NanoCpus'] == 500_000_000
    assert not db['HostConfig']['PortBindings']
    assert db['Config']['Cmd'] == MYSQL_ARGS
    assert [m['Name'] for m in db['Mounts'] if m['Destination'] == '/var/lib/mysql'] == [p['databaseVolume']]
    for name in (p['volume'], p['databaseVolume']):
        assert json.loads(docker('volume', 'inspect', name))[0]['Labels'][LABEL] == p['runId']
    for container in ([db, halo] if halo is not None else [db]):
        assert set(container['NetworkSettings']['Networks']) == {p['network']}
        assert not container['HostConfig']['Privileged']
    network = json.loads(docker('network', 'inspect', p['network']))[0]
    assert network['Labels'][LABEL] == p['runId'] and not network['Internal']
    if halo is not None:
        assert 'SPRING_R2DBC_URL=r2dbc:pool:mysql://halodb:3306/halo' in halo['Config']['Env']
        assert 'SPRING_SQL_INIT_PLATFORM=mysql' in halo['Config']['Env']
    return db


def sql(p, query):
    # The existing container secret is expanded only inside its shell, never put in argv or reports.
    return docker('exec', p['databaseContainer'], 'sh', '-c',
                  'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql --user=halo --host=127.0.0.1 --protocol=tcp '
                  '--batch --raw --skip-column-names --default-character-set=utf8mb4 halo "$@"',
                  'mysql', '-e', query)


def database_ready(p):
    started = time.monotonic()
    last = None
    for _ in range(180):
        state = json.loads(docker('inspect', p['databaseContainer']))[0]['State']
        if not state['Running']:
            raise RuntimeError(f"MySQL stopped during startup: exit={state['ExitCode']} OOM={state['OOMKilled']}")
        try:
            if sql(p, 'SELECT 1') == '1':
                return time.monotonic() - started
        except RuntimeError as error:
            if not any(code in str(error) for code in ('ERROR 2002 ', 'ERROR 2003 ')):
                raise
            last = error
        time.sleep(1)
    raise TimeoutError('MySQL readiness timed out') from last


def ensure_containers():
    from m7_02_env import BASE, LABEL, POINTER, PRIVATE, PROFILE, read
    assert MYSQL_PROFILE
    PRIVATE.mkdir(parents=True, exist_ok=True)
    if POINTER.exists():
        p = read(POINTER)
        halo = json.loads(docker('inspect', p['container']))[0]
        db = validate_database(p, halo)
        assert halo['State']['Running'] and db['State']['Running'], 'existing stopped/failed test needs explicit investigation'
        database_ready(p)
        return
    mysql = json.loads(docker('image', 'inspect', MYSQL_TAG))[0]
    pinned = next(value for value in mysql['RepoDigests'] if value.startswith('registry-1.docker.io/library/mysql@'))
    # Keep every old volume. Only the identified, completed H2 performance target may release 8093.
    with socket.socket() as probe:
        occupied = probe.connect_ex(('127.0.0.1', 8093)) == 0
    if occupied:
        old = read(ROOT / '.dev/m7-02-shards/environment.json')
        assert old['base'] == BASE and old['container'].startswith('qsl-m7-02-')
        raw = json.loads(docker('inspect', old['container']))[0]
        assert raw['Config']['Labels'][LABEL] == old['runId'] and raw['Config']['Image'] == IMAGE
        assert raw['HostConfig']['PortBindings'] == {'8090/tcp': [{'HostIp': '127.0.0.1', 'HostPort': '8093'}]}
        docker('stop', '-t', '30', old['container'])
    with socket.socket() as probe:
        assert probe.connect_ex(('127.0.0.1', 8093)) != 0, '8093 still occupied'
    run_id = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ').lower() + '-' + secrets.token_hex(4)
    name = 'qsl-m7-02-' + run_id
    p = {'base': BASE, 'runId': run_id, 'profile': PROFILE, 'container': name, 'volume': name,
         'databaseContainer': name + '-mysql', 'databaseVolume': name + '-mysql',
         'network': name + '-network', 'mysqlImage': pinned, 'stage': 'allocated'}
    assert name not in docker('ps', '-a', '--format', '{{.Names}}').splitlines()
    write(POINTER, p)
    password = secrets.token_hex(24)
    (PRIVATE / 'mysql.env').write_text('MYSQL_DATABASE=halo\nMYSQL_USER=halo\nMYSQL_PASSWORD=' + password
        + '\nMYSQL_ROOT_PASSWORD=' + secrets.token_hex(24) + '\n', encoding='utf-8', newline='\n')
    (PRIVATE / 'halo.env').write_text('SPRING_R2DBC_URL=r2dbc:pool:mysql://halodb:3306/halo\n'
        + 'SPRING_R2DBC_USERNAME=halo\nSPRING_R2DBC_PASSWORD=' + password
        + '\nSPRING_SQL_INIT_PLATFORM=mysql\n', encoding='utf-8', newline='\n')
    docker('network', 'create', '--label', LABEL + '=' + run_id, p['network'])
    for volume in (p['volume'], p['databaseVolume']):
        docker('volume', 'create', '--label', LABEL + '=' + run_id, volume)
    docker('run', '-d', '--name', p['databaseContainer'], '--label', LABEL + '=' + run_id,
           '--network', p['network'], '--network-alias', 'halodb', '--cpus', '0.5',
           '--memory', str(MYSQL_MEMORY), '--memory-swap', str(MYSQL_MEMORY),
           '--env-file', str(PRIVATE / 'mysql.env'), '-v', p['databaseVolume'] + ':/var/lib/mysql',
           p['mysqlImage'], *MYSQL_ARGS)
    start_halo(p)


def start_halo(p):
    from m7_02_env import LABEL, POINTER, PRIVATE, JVM_OPTS, MEMORY, PROFILE
    assert p['stage'] == 'allocated' and p['container'] not in docker('ps', '-a', '--format', '{{.Names}}').splitlines()
    validate_database(p)
    database_ready(p)
    docker('run', '-d', '--name', p['container'], '--label', LABEL + '=' + p['runId'],
           '--network', p['network'], '--network-alias', 'halo', '--cpus', '1.5',
           '--memory', str(MEMORY), '--memory-swap', str(MEMORY), '-p', '127.0.0.1:8093:8090',
           '--env-file', str(PRIVATE / 'halo.env'), '-e', 'JVM_OPTS=' + JVM_OPTS,
           *(['-e', 'QSL_M702_CPU_PROBE=true'] if PROFILE in ('mysql-cpu', 'mysql-hotspots') else []),
           '-v', p['volume'] + ':/root/.halo2', '--entrypoint', 'sh', IMAGE,
           '-c', JAVA_ENTRYPOINT, '--halo.external-url=http://localhost:8093')
    p['stage'] = 'started'
    write(POINTER, p)


def database_evidence(p):
    columns = ['version', 'bufferPoolBytes', 'maxConnections', 'performanceSchema',
               'flushLogAtCommit', 'syncBinlog', 'logBin', 'characterSet', 'collation']
    values = sql(p, 'SELECT VERSION(),@@innodb_buffer_pool_size,@@max_connections,@@performance_schema,'
                    '@@innodb_flush_log_at_trx_commit,@@sync_binlog,@@log_bin,@@character_set_server,@@collation_server').split('\t')
    assert len(values) == len(columns)
    assert values[0].startswith('8.4.') and values[4:6] == ['1', '1'], 'expected native durable commit settings'
    return {'database': dict(zip(columns, values)), 'databaseCpuLimit': .5,
            'databaseMemoryBytes': MYSQL_MEMORY, 'totalCpuLimit': 2,
            'totalMemoryLimitBytes': 2048 * 1024 ** 2, 'usageTargetPercent': 75,
            'hostOperatingSystemIncluded': False}


def resource_snapshot(container):
    from m7_02_env import POINTER, PROFILE, read
    assert MYSQL_PROFILE
    p = read(POINTER)
    assert container == p['container'] and p['profile'] == PROFILE
    values = {}
    for label, name in [('halo', p['container']), ('mysql', p['databaseContainer'])]:
        rows = docker('exec', name, 'sh', '-c',
            'cat /sys/fs/cgroup/memory.current /sys/fs/cgroup/memory.peak /sys/fs/cgroup/memory.swap.current; '
            "awk '/VmRSS:|VmHWM:/ {print $2}' /proc/1/status; "
            "awk '/usage_usec|nr_throttled|throttled_usec/ {print $2}' /sys/fs/cgroup/cpu.stat; "
            "awk '/oom_kill / {print $2}' /sys/fs/cgroup/memory.events").splitlines()
        assert len(rows) == 9, 'unexpected cgroup/process fields'
        values[label] = dict(zip(['memoryCurrentBytes', 'memoryPeakSinceBootBytes', 'swapBytes',
            'processHwmKiB', 'processRssKiB', 'cpuUsageMicroseconds', 'cpuThrottledPeriods',
            'cpuThrottledMicroseconds', 'oomKills'], map(int, rows)))
    combined = sum(value['memoryCurrentBytes'] for value in values.values())
    assert all(value['swapBytes'] == 0 for value in values.values())
    database_bytes = int(docker('exec', p['databaseContainer'], 'du', '-sb', '/var/lib/mysql').split()[0])
    return {'containerCurrentBytes': combined, 'memoryPercentOf2GiB': combined / (2048 * 1024 ** 2) * 100,
            'processRssKiB': sum(value['processRssKiB'] for value in values.values()),
            'databaseFileBytes': database_bytes,
            'cpuUsageMicroseconds': sum(value['cpuUsageMicroseconds'] for value in values.values()),
            'services': values}


def capture_restart(p, directory, report):
    """Stop Halo for a stable audit read; restart both services under their original limits."""
    directory.mkdir(parents=True, exist_ok=False)
    docker('stop', '-t', '30', p['container'])
    try:
        data = sql(p, "SELECT name,OCTET_LENGTH(data),HEX(data) FROM extensions WHERE name LIKE '%/dailyaudits/%' ORDER BY name")
        (directory / 'audit.tsv').write_text(data + '\n', encoding='utf-8', newline='\n')
        documents = []
        for line in data.splitlines():
            _, size, hexadecimal = line.split('\t')
            raw = bytes.fromhex(hexadecimal)
            value = json.loads(raw)
            assert len(raw) == int(size) and value['kind'] == 'DailyAudit'
            documents.append({'name': value['metadata']['name'], 'events': len(value['spec']['entries']),
                              'serializedExtensionBytes': len(raw), 'sha256': hashlib.sha256(raw).hexdigest()})
        assert documents
        write(directory / 'audits.json', documents)
        report['auditDocuments'] = documents
        report['databaseDirectoryBytesBeforeStop'] = int(docker('exec', p['databaseContainer'], 'du', '-sb', '/var/lib/mysql').split()[0])
        docker('stop', '-t', '60', p['databaseContainer'])
        report['stoppedStates'] = {}
        for label, name in [('halo', p['container']), ('mysql', p['databaseContainer'])]:
            state = json.loads(docker('inspect', name))[0]['State']
            report['stoppedStates'][label] = {key: state[key] for key in ('Status', 'ExitCode', 'OOMKilled')}
            assert not state['Running'] and not state['OOMKilled']
    finally:
        begin = time.monotonic()
        docker('start', p['databaseContainer'])
        report['databaseReadySinceCommandSeconds'] = database_ready(p)
        docker('start', p['container'])
    return begin
