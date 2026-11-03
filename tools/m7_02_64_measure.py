"""Ordinary-package 64-event shard comparison; stop after 5000 for review before the remaining cases."""

import argparse
from datetime import datetime, timezone
import os

assert os.environ.get('QSL_M702_PROFILE') == 'mysql-64'
from m7_02_env import CREDENTIALS, PRIVATE, ROOT, Client, docker, read, target, write
import m7_02_measure as measure
import m7_02_writers as writers
from m7_02_final_verify import main as final_verify
from m7_02_mysql import sql


def checkpoint(label):
    p, _ = target()
    destination = ROOT / 'docs/delivery/evidence' / ('m7-02-64-disk-' + p['runId'] + '-' + label + '.json')
    assert not destination.exists(), 'preserve earlier checkpoint'
    names = docker('exec', p['databaseContainer'], 'cat', '/var/lib/mysql/binlog.index').splitlines()
    files = ['/var/lib/mysql/' + name.removeprefix('./') for name in names]
    assert all(name.startswith('/var/lib/mysql/binlog.') and name.rsplit('.', 1)[-1].isdigit() for name in files)
    sizes = [int(docker('exec', p['databaseContainer'], 'stat', '-c', '%s', name)) for name in files]
    config = sql(p, 'SELECT @@binlog_row_image,@@binlog_format,@@binlog_expire_logs_seconds,@@sync_binlog,@@innodb_flush_log_at_trx_commit,@@performance_schema,@@innodb_buffer_pool_size')
    assert config == 'FULL\tROW\t2592000\t1\t1\t1\t134217728', 'database settings changed'
    output = {'runId': p['runId'], 'at': datetime.now(timezone.utc).isoformat(), 'checkpoint': label,
              'binlogBytes': sum(sizes), 'binlogFiles': len(files),
              'directoryLogicalBytes': int(docker('exec', p['databaseContainer'], 'du', '-sb', '/var/lib/mysql').split()[0]),
              'directoryAllocatedBytes': int(docker('exec', p['databaseContainer'], 'du', '-sB1', '/var/lib/mysql').split()[0]),
              'settings': config,
              'auditShardsEventsBytes': sql(p, "SELECT COUNT(*),SUM(JSON_LENGTH(CONVERT(data USING utf8mb4),'$.spec.entries')),SUM(OCTET_LENGTH(data)) FROM extensions WHERE name LIKE '%/dailyaudits/%'")}
    write(destination, output)
    print('PASS checkpoint', label, 'binlog bytes', output['binlogBytes'], flush=True)


def first():
    p, _ = target()
    assert p['stage'] == 'ready'
    measure.prepare()
    checkpoint('prepared')
    measure.tier(1000, 0)
    measure.verify(1000, True)
    checkpoint('1000')
    measure.tier(5000, 5)
    measure.verify(5000, True)
    checkpoint('5000')
    print('PASS first comparison; review latency and resources before remaining workloads', flush=True)


def remaining():
    measure.tier(10000, 5)
    measure.verify(10000, True)
    checkpoint('10000')
    fixture = read(PRIVATE / 'fixture.json')
    owner = Client(read(CREDENTIALS)['owner'])
    write(PRIVATE / 'main-before-writes.json', measure.verify_sample(owner, fixture, 10000))
    writers.prepare(False)
    writers.run(False, False)
    writers.run(True, False)
    writers.prepare(True)
    writers.run(False, True)
    writers.run(True, True)
    final_verify()
    checkpoint('final')
    print('PASS full ordinary-package 64-event comparison', flush=True)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=['first', 'remaining'])
    {'first': first, 'remaining': remaining}[parser.parse_args().mode]()
