"""Read-only, narrowly scoped accounting of the measured MySQL 8.4 CRC32/FULL binlogs.

No SQL is replayed, no server settings are changed, and no row contents enter the report.
Only the inspected Halo extensions(name VARCHAR, data LONGBLOB, version BIGINT)
schema is decoded; other tables are accounted at event level. Not a recovery tool.
"""

import argparse
from collections import defaultdict
from datetime import datetime, timezone
import struct
import subprocess
import zlib

from m7_02_env import PROFILE, ROOT, docker, target, write
from m7_02_mysql import sql


def exact(stream, count):
    value = stream.read(count)
    assert len(value) == count, 'truncated binlog snapshot'
    return value


def main(expected_run):
    assert PROFILE in ('mysql-1g', 'mysql-64')
    p, _ = target()
    assert p['runId'] == expected_run, 'explicit measured fixture required'
    assert sql(p, 'SELECT @@binlog_checksum,@@binlog_row_image,@@binlog_format') == 'CRC32\tFULL\tROW'
    files = docker('exec', p['databaseContainer'], 'cat', '/var/lib/mysql/binlog.index').splitlines()
    files = ['/var/lib/mysql/' + name.removeprefix('./') for name in files]
    assert all(name.startswith('/var/lib/mysql/binlog.') and name.rsplit('.', 1)[-1].isdigit() for name in files)
    sizes = {name: int(docker('exec', p['databaseContainer'], 'stat', '-c', '%s', name)) for name in files}
    totals = defaultdict(lambda: defaultdict(int))
    report = {'runId': p['runId'], 'profile': PROFILE, 'at': datetime.now(timezone.utc).isoformat(), 'passed': False,
              'method': 'bounded read of file prefixes; CRC32 for every event; no SQL replay',
              'files': [], 'extensionKinds': totals}
    output = ROOT / 'docs/delivery/evidence' / ('m7-02-mysql-binlog-' + p['runId'] + '.json')
    assert not output.exists(), 'preserve earlier accounting evidence'
    event_counts = defaultdict(int)
    event_bytes = defaultdict(int)
    table_bytes = defaultdict(int)
    try:
        for name, length in sizes.items():
            tables = {}
            proc = subprocess.Popen(['docker', 'exec', p['databaseContainer'], 'head', '-c', str(length), name],
                                    stdout=subprocess.PIPE, stderr=subprocess.PIPE)
            count, offset = 0, 4
            try:
                assert exact(proc.stdout, 4) == b'\xfebin'
                while offset < length:
                    header = exact(proc.stdout, 19)
                    timestamp, kind, server, size, end, flags = struct.unpack('<IBIIIH', header)
                    assert 23 <= size <= 256 * 1024 * 1024 and offset + size <= length
                    body = exact(proc.stdout, size - 19)
                    # MySQL masks the mutable IN_USE bit only on FORMAT_DESCRIPTION_EVENT.
                    crc_header = bytearray(header)
                    if kind == 15:
                        crc_header[17] &= 0xfe
                    assert zlib.crc32(crc_header + body[:-4]) == int.from_bytes(body[-4:], 'little'), 'CRC32 mismatch'
                    assert end == offset + size, 'unexpected event position'
                    event_counts[str(kind)] += 1
                    event_bytes[str(kind)] += size
                    if kind == 19:  # TABLE_MAP_EVENT
                        table_id = int.from_bytes(body[:6], 'little')
                        i = 8
                        n = body[i]; i += 1
                        database = body[i:i+n].decode('utf-8'); i += n + 1
                        n = body[i]; i += 1
                        table = body[i:i+n].decode('utf-8'); i += n + 1
                        tables[table_id] = database + '.' + table
                        if tables[table_id] == 'halo.extensions':
                            assert body[i:i+8] == bytes.fromhex('030ffc0803fc0304'), 'unrecognized Extension schema'
                    elif kind in (30, 31, 32):  # V2 write/update/delete rows
                        table_id = int.from_bytes(body[:6], 'little')
                        table = tables[table_id]
                        table_bytes[table] += size
                        if table == 'halo.extensions':
                            i = 8 + int.from_bytes(body[8:10], 'little')
                            assert body[i] == 3; i += 1
                            assert body[i] & 7 == 7; i += 1
                            if kind == 31:
                                assert body[i] & 7 == 7; i += 1

                            def row():
                                nonlocal i
                                nulls = body[i]; i += 1
                                assert not nulls & 1, 'null primary key'
                                n = int.from_bytes(body[i:i+2], 'little'); i += 2
                                key = body[i:i+n].decode('utf-8'); i += n
                                data_bytes = 0
                                if not nulls & 2:
                                    data_bytes = int.from_bytes(body[i:i+4], 'little'); i += 4 + data_bytes
                                if not nulls & 4:
                                    i += 8
                                return key, data_bytes

                            first, first_size = row()
                            before, after = (0, first_size) if kind == 30 else (first_size, 0)
                            if kind == 31:
                                second, after = row()
                                assert first == second, 'primary key changed'
                            assert i == len(body) - 4, 'expected exactly one complete Extension row operation'
                            resource = first.rsplit('/', 2)[-2]
                            values = totals[resource]
                            values['events'] += 1
                            values[{30: 'inserts', 31: 'updates', 32: 'deletes'}[kind]] += 1
                            values['wireBytes'] += size
                            values['beforeBlobBytes'] += before
                            values['afterBlobBytes'] += after
                    offset += size
                    count += 1
                assert proc.stdout.read(1) == b'' and proc.wait(timeout=30) == 0
                assert not proc.stderr.read(), 'reader stderr; inspect before trusting result'
            finally:
                if proc.poll() is None:
                    proc.terminate()
                    proc.wait(timeout=30)
            report['files'].append({'name': name.rsplit('/', 1)[-1], 'bytes': length, 'events': count,
                                    'crcAndBoundariesPassed': True})
            write(output, report)
            print('PASS scanned', name.rsplit('/', 1)[-1], length, 'bytes', count, 'events', flush=True)
        report.update(passed=True, eventCounts=event_counts, eventBytes=event_bytes, tableRowEventBytes=table_bytes)
        assert sum(event_bytes.values()) + 4 * len(files) == sum(sizes.values())
        report['totalBinlogBytes'] = sum(sizes.values())
    finally:
        write(output, report)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--run-id', required=True)
    main(parser.parse_args().run_id)
