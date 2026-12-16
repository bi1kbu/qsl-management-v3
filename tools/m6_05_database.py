"""Inspect an offline M6-05 H2 copy using the exact database driver's JDBC shell.

Never attaches to a live database. Raw Extension bytes stay in ignored .dev;
checked-in evidence contains only kinds, counts and digests.
"""

import argparse
import csv
import hashlib
import json
from pathlib import Path
import tarfile
import yaml

import m0_recovery as cold
from m6_05_recovery import DIRECTORY, POINTER, read, write


def inspect(archive, output):
    archive, output = Path(archive).resolve(), Path(output).resolve()
    if not archive.is_relative_to(DIRECTORY.resolve()) or not output.is_relative_to(DIRECTORY.resolve()):
        raise ValueError('inspection inputs and outputs must stay inside the dedicated private recovery directory')
    output.mkdir(parents=True, exist_ok=False)
    with tarfile.open(archive, 'r:gz') as tar:
        members = [member for member in tar.getmembers() if member.name in ('db/halo.mv.db', './db/halo.mv.db')]
        if len(members) != 1 or not members[0].isfile():
            raise ValueError('archive must contain exactly one regular H2 database file')
        data = tar.extractfile(members[0]).read()
    database = output / 'input'
    database.mkdir()
    (database / 'halo.mv.db').write_bytes(data)
    result = output / 'result'
    result.mkdir()
    config = yaml.safe_load(cold.docker('run', '--rm', '--network', 'none', '--entrypoint', 'cat',
        cold.IMAGE, '/application/BOOT-INF/classes/application.yaml'))['spring']['r2dbc']
    if any('${' in str(config[key]) for key in ('username', 'password')):
        raise ValueError('unresolved database credentials; inspect the fixed deployment configuration')

    def sql(statement):
        return cold.docker('run', '--rm', '--network', 'none', '--entrypoint', 'java',
            '--mount', f'type=bind,source={database},target=/input,readonly',
            '--mount', f'type=bind,source={result},target=/out', cold.IMAGE,
            '-cp', '/application/BOOT-INF/lib/h2-2.4.240.jar', 'org.h2.tools.Shell',
            '-url', 'jdbc:h2:file:/input/halo;ACCESS_MODE_DATA=r;IFEXISTS=TRUE;DB_CLOSE_ON_EXIT=FALSE;MODE=MySQL',
            '-user', str(config['username']), '-password', str(config['password']), '-sql', statement)

    sql("CALL CSVWRITE('/out/schema.csv', 'SELECT TABLE_NAME, COLUMN_NAME, DATA_TYPE FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_SCHEMA=''PUBLIC''')")
    with (result / 'schema.csv').open(encoding='utf-8', newline='') as handle:
        columns = list(csv.DictReader(handle))
    assert {(row['COLUMN_NAME'], row['DATA_TYPE']) for row in columns if row['TABLE_NAME'] == 'EXTENSIONS'} == {
        ('NAME', 'CHARACTER VARYING'), ('DATA', 'BINARY LARGE OBJECT'), ('VERSION', 'BIGINT')}
    sql("CALL CSVWRITE('/out/extensions.csv', 'SELECT NAME, VERSION, RAWTOHEX(DATA) AS PAYLOAD FROM EXTENSIONS ORDER BY NAME')")
    csv.field_size_limit(64 * 1024 * 1024)
    records, counts = {}, {}
    with (result / 'extensions.csv').open(encoding='utf-8', newline='') as handle:
        for row in csv.DictReader(handle):
            payload = bytes.fromhex(row['PAYLOAD'])
            value = json.loads(payload)
            records[row['NAME']] = {'version': row['VERSION'], 'sha256': hashlib.sha256(payload).hexdigest(),
                                     'kind': value['kind'], 'apiVersion': value['apiVersion']}
            if value['apiVersion'].startswith('qsl-management-v3.bi1kbu.com/'):
                counts[value['kind']] = counts.get(value['kind'], 0) + 1
    write(output / 'inventory.json', {'databaseSha256': hashlib.sha256(data).hexdigest(),
                                      'records': records, 'businessCounts': counts}, exclusive=True)
    print('PASS offline Extension inventory:', json.dumps(counts, sort_keys=True))


def compare(baseline, restored):
    baseline, restored = Path(baseline), Path(restored)
    original, current = read(baseline / 'inventory.json'), read(restored / 'inventory.json')
    assert len(original['businessCounts']) == 22 and original['businessCounts'] == current['businessCounts']
    business = {name: value for name, value in original['records'].items()
                if value['apiVersion'].startswith('qsl-management-v3.bi1kbu.com/') and value['kind'] != 'DailyAudit'}
    assert all(current['records'].get(name) == value for name, value in business.items()), 'business bytes/version changed'

    def documents(directory):
        csv.field_size_limit(64 * 1024 * 1024)
        with (directory / 'result/extensions.csv').open(encoding='utf-8', newline='') as handle:
            return {row['NAME']: json.loads(bytes.fromhex(row['PAYLOAD'])) for row in csv.DictReader(handle)}

    before, after = documents(baseline), documents(restored)
    audit_count, native_count, extra_actions = 0, 0, {}
    for name, value in before.items():
        if value['kind'] == 'DailyAudit':
            entries = value['spec']['entries']
            assert after[name]['spec']['entries'][:len(entries)] == entries, 'original audit sequence changed'
            audit_count += len(entries)
            for entry in after[name]['spec']['entries'][len(entries):]:
                assert entry['changes'] == [], 'unexpected business write in a read-only replay'
                extra_actions[entry['action']] = extra_actions.get(entry['action'], 0) + 1
        if value['kind'] in ('User', 'RoleBinding', 'ConfigMap', 'Attachment', 'Policy', 'Group'):
            current_value = after[name]
            assert value.get('spec') == current_value.get('spec'), 'native dependency spec changed: ' + value['kind']
            assert value['metadata'].get('creationTimestamp') == current_value['metadata'].get('creationTimestamp'), \
                'native object identity changed: ' + value['kind']
            native_count += 1
    result = {'passed': True, 'businessKinds': 22, 'exactBusinessObjectsExcludingAppendedAudit': len(business),
              'businessCounts': original['businessCounts'], 'originalAuditEntriesPreserved': audit_count,
              'appendedReadActions': extra_actions, 'nativeDependenciesIdentityAndSpecPreserved': native_count}
    print('PASS offline preservation:', len(business), 'business objects;', audit_count, 'original audit entries;', native_count, 'native dependencies')
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--archive')
    parser.add_argument('--output', required=True)
    args = parser.parse_args()
    archive = args.archive or str(Path(read(POINTER)['directory']) / 'halo-home.tar.gz')
    inspect(archive, args.output)


if __name__ == '__main__':
    main()
