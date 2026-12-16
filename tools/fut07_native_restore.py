"""Restore the unchanged, explicitly supplied native backup into the isolated 8097 run.

Never retries a restore. Original account login after restoration belongs to the user.
All raw source/readback data stays in .dev; printed results contain counts only.
"""
import argparse
import base64
from collections import Counter
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import secrets
import shlex
import urllib.error
import urllib.request
import zipfile

import fut07_restore_env as env
from m0_recovery import docker

ARCHIVE = Path('F:/halo/20261113000000-cron-backup-iosdd4jf.zip')
SOURCE_SHA = '1b4a23f09b132492053c688e2a6206d6ead6f7d17ff384ab580925bb889b91b3'
OLD_GROUP = 'qsl-management.bi1kbu.com'
PREFIX = '/registry/' + OLD_GROUP + '/'
ENDPOINT = '/apis/console.api.migration.halo.run/v1alpha1/restorations'
ATTEMPT = env.PRIVATE / 'native-restore.json'
INSPECTABLE_STATES = {'RESTORED', 'RESULT_REQUIRES_INSPECTION', 'RESPONSE_REQUIRES_INSPECTION'}


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def stamp():
    return datetime.now(timezone.utc).isoformat()


def save(path, value, exclusive=False):
    with path.open('x' if exclusive else 'w', encoding='utf-8', newline='\n') as output:
        output.write(json.dumps(value, ensure_ascii=False, indent=2) + '\n')


def digest(path):
    with path.open('rb') as source:
        return hashlib.file_digest(source, 'sha256').hexdigest()


def guarded(run_id):
    p, halo = env.target()
    require(p['runId'] == run_id and p['base'] == 'http://127.0.0.1:8097',
            'Expected this recorded 8097 target only')
    return p, halo


def source_objects():
    require(digest(ARCHIVE) == SOURCE_SHA, 'Original archive differs from the approved source')
    with zipfile.ZipFile(ARCHIVE) as archive:
        require(archive.testzip() is None, 'Original archive CRC failed')
        stores = json.loads(archive.read('extensions.data').decode('utf-8'))
    result = {}
    for store in stores:
        if not store['name'].startswith(PREFIX):
            continue
        data = json.loads(base64.b64decode(store['data'], validate=True).decode('utf-8'))
        require(data['apiVersion'].split('/')[0] == OLD_GROUP, 'Source storage identity mismatch')
        require(store['name'] not in result, 'Duplicate old source identity')
        result[store['name']] = data
    require(len(result) > 0, 'Original backup lacks old QSL objects')
    return result


def sql_read(p, sql):
    guarded(p['runId'])
    # Credentials are expanded inside the recorded database container, never printed or interpolated.
    command = ('MYSQL_PWD="$MYSQL_PASSWORD" exec mysql --user=halo --host=127.0.0.1 '
               '--protocol=tcp --default-character-set=utf8mb4 --batch --raw '
               '--skip-column-names halo -e ' + shlex.quote(sql))
    return docker('exec', p['databaseContainer'], 'sh', '-c', command)


def database_objects(p):
    sql = ("SET SESSION TRANSACTION READ ONLY; START TRANSACTION; "
           "SELECT name, HEX(data), version FROM extensions WHERE name LIKE '"
           + PREFIX + "%' ORDER BY name; COMMIT;")
    result = {}
    for row in sql_read(p, sql).splitlines():
        name, data, version = row.split('\t')
        require(name.startswith(PREFIX) and name not in result, 'Unexpected QSL store identity')
        raw = bytes.fromhex(data)
        result[name] = {'data': json.loads(raw.decode('utf-8')), 'version': int(version),
                        'sha256': hashlib.sha256(raw).hexdigest()}
    return result


def restore(run_id):
    p, halo = guarded(run_id)
    report = env.read(env.PRIVATE / 'isolation-report.json')
    require(report['runId'] == run_id and report['passed'] is True,
            'Passing isolation probes for this run are required')
    require(report['haloContainerId'] == halo['Id']
            and report['haloStartedAt'] == halo['State']['StartedAt'],
            'Isolation probes do not match this actual Halo process')
    require(not ATTEMPT.exists(), 'A restore attempt already exists; inspect it, never retry blindly')
    source = source_objects()
    require(not database_objects(p), 'Target already contains old QSL data')
    require(sql_read(p, "SELECT COUNT(*) FROM extensions WHERE name LIKE '/registry/qsl-management-v3.bi1kbu.com/%'") == '0',
            'Target contains 3.0 QSL data')
    admin = env.Client(env.read(env.CREDENTIALS)['admin'])
    record = {'runId': run_id, 'sourceSha256': SOURCE_SHA, 'sourceBytes': ARCHIVE.stat().st_size,
              'sourceOldQslCounts': dict(Counter(d['kind'] for d in source.values())),
              'startedAt': stamp(), 'state': 'SUBMITTING', 'archiveModified': False,
              'nextLogin': 'Original production account, entered by the user'}
    save(ATTEMPT, record, exclusive=True)
    boundary = 'fut07-' + secrets.token_hex(16)
    prefix = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; '
              'filename="backup.zip"\r\nContent-Type: application/zip\r\n\r\n').encode('ascii')
    suffix = f'\r\n--{boundary}--\r\n'.encode('ascii')

    def content():
        yield prefix
        with ARCHIVE.open('rb') as stream:
            yield from iter(lambda: stream.read(1024 * 1024), b'')
        yield suffix

    request = urllib.request.Request(p['base'] + ENDPOINT, method='POST', data=content(), headers={
        'Accept': 'text/plain', 'X-Requested-With': 'XMLHttpRequest',
        'Content-Type': 'multipart/form-data; boundary=' + boundary,
        'Content-Length': str(len(prefix) + ARCHIVE.stat().st_size + len(suffix)),
    })
    guarded(run_id)
    try:
        with admin.opener.open(request, timeout=1800) as response:
            status, body = response.status, response.read()
    except urllib.error.HTTPError as error:
        status, body = error.code, error.read()
    except Exception as error:
        # An interrupted HTTP request does not prove rollback. Persist uncertainty and stop.
        record.update(state='RESULT_REQUIRES_INSPECTION', errorType=type(error).__name__, finishedAt=stamp())
        save(ATTEMPT, record)
        raise RuntimeError('Restore response unavailable; inspect the isolated target, do not retry') from None
    (env.PRIVATE / 'native-restore-response.bin').write_bytes(body)
    record.update(state='RESTORED' if status == 200 and body == b'Restored successfully!' else 'RESPONSE_REQUIRES_INSPECTION',
                  responseStatus=status, finishedAt=stamp(), sourceSha256After=digest(ARCHIVE))
    save(ATTEMPT, record)
    require(record['sourceSha256After'] == SOURCE_SHA, 'Original archive changed')
    require(record['state'] == 'RESTORED', 'Unexpected restore response; inspect private response, do not retry')
    print('PASS original native ZIP restored on 8097; original account login required', flush=True)


def comparable(data):
    value = json.loads(json.dumps(data))
    value.get('metadata', {}).pop('version', None)
    return value


def changed_paths(left, right, path=''):
    if isinstance(left, dict) and isinstance(right, dict):
        result = []
        for key in sorted(left.keys() | right.keys()):
            next_path = path + '/' + key
            if key not in left or key not in right:
                result.append(next_path)
            else:
                result.extend(changed_paths(left[key], right[key], next_path))
        return result
    # JSON types are part of the source: Python equality treats True == 1.
    if type(left) is not type(right):
        return [path or '/']
    if isinstance(left, list):
        if len(left) != len(right):
            return [path or '/']
        return [p for index, (a, b) in enumerate(zip(left, right))
                for p in changed_paths(a, b, path + '/' + str(index))]
    return [] if left == right else [path or '/']


def readback(run_id, label):
    require(label in ('after-restore', 'after-restart'), 'Unsupported readback stage')
    paths = [env.PRIVATE / (label + suffix) for suffix in
             ('-qsl-stores.json', '-differences.json', '-summary.json')]
    require(not any(path.exists() for path in paths), 'This stage already has evidence; do not overwrite it')
    p, halo = guarded(run_id)
    record = env.read(ATTEMPT)
    require(record['runId'] == run_id and record['state'] in INSPECTABLE_STATES,
            'A completed or uncertain restore attempt for this run is required')
    if label == 'after-restart':
        before = env.read(env.PRIVATE / 'after-restore-summary.json')
        require(before['runId'] == run_id and before['haloContainerId'] == halo['Id']
                and before['haloStartedAt'] != halo['State']['StartedAt'],
                'The recorded restored Halo has not restarted')
    source, actual = source_objects(), database_objects(p)
    with zipfile.ZipFile(ARCHIVE) as archive:
        stores = json.loads(archive.read('extensions.data').decode('utf-8'))
    byte_equal = Counter()
    byte_changed = []
    version_equal = 0
    metadata_version_changed = 0
    for store in stores:
        if store['name'] not in actual:
            continue
        raw = base64.b64decode(store['data'], validate=True)
        if hashlib.sha256(raw).hexdigest() == actual[store['name']]['sha256']:
            byte_equal[source[store['name']]['kind']] += 1
        else:
            byte_changed.append(store['name'])
        if store['version'] == actual[store['name']]['version']:
            version_equal += 1
        if changed_paths(source[store['name']].get('metadata', {}).get('version'),
                         actual[store['name']]['data'].get('metadata', {}).get('version')):
            metadata_version_changed += 1
    save(paths[0], actual, exclusive=True)
    missing = sorted(source.keys() - actual.keys())
    added = sorted(actual.keys() - source.keys())
    differences = []
    equal = Counter()
    for name in sorted(source.keys() & actual.keys()):
        left, right = comparable(source[name]), comparable(actual[name]['data'])
        field_paths = changed_paths(left, right)
        if not field_paths:
            equal[left['kind']] += 1
        else:
            differences.append({'name': name, 'kind': left['kind'], 'paths': field_paths})
    save(paths[1], {'missing': missing, 'added': added,
                    'changed': differences, 'byteChanged': byte_changed}, exclusive=True)
    summary = {'runId': run_id, 'stage': label, 'recordedAt': stamp(), 'restoreState': record['state'],
               'sourceSha256': SOURCE_SHA, 'sourceUnchanged': digest(ARCHIVE) == SOURCE_SHA,
               'haloContainerId': halo['Id'], 'haloStartedAt': halo['State']['StartedAt'],
               'sourceCounts': dict(Counter(d['kind'] for d in source.values())),
               'restoredCounts': dict(Counter(d['data']['kind'] for d in actual.values())),
               'exactDataBytesEqual': dict(byte_equal), 'storageVersionEqualCount': version_equal,
               'byteChangedCount': len(byte_changed), 'embeddedMetadataVersionChangedCount': metadata_version_changed,
               'equalExceptHaloVersion': dict(equal), 'missing': len(missing), 'added': len(added),
               'changedKinds': dict(Counter(d['kind'] for d in differences)),
               'changedFieldPaths': dict(Counter(path for d in differences for path in d['paths'])),
               'scope': 'Read-only database source comparison, not 3.0 migration execution'}
    save(paths[2], summary, exclusive=True)
    print(json.dumps(summary, ensure_ascii=False, indent=2), flush=True)


def files(run_id, label):
    require(label in ('after-restore', 'after-restart'), 'Unsupported file verification stage')
    p, halo = guarded(run_id)
    prefix = '' if label == 'after-restore' else 'after-restart-'
    paths = [env.PRIVATE / (prefix + name) for name in ('restored-file-hashes.json', 'restored-files-summary.json')]
    require(not any(path.exists() for path in paths), 'File evidence already exists; do not overwrite it')
    record = env.read(ATTEMPT)
    require(record['runId'] == run_id and record['state'] in INSPECTABLE_STATES,
            'A completed or uncertain restore attempt for this run is required')
    if label == 'after-restart':
        before = env.read(env.PRIVATE / 'after-restore-summary.json')
        require(before['runId'] == run_id and before['haloContainerId'] == halo['Id']
                and before['haloStartedAt'] != halo['State']['StartedAt'], 'Restart not observed')
    require(digest(ARCHIVE) == SOURCE_SHA, 'Original source differs')
    expected = {}
    with zipfile.ZipFile(ARCHIVE) as archive:
        for entry in archive.infolist():
            if entry.is_dir() or not entry.filename.startswith('workdir/attachments/'):
                continue
            require('..' not in entry.filename.split('/'), 'Unsafe original attachment path')
            path = '/root/.halo2/' + entry.filename.removeprefix('workdir/')
            require(path not in expected, 'Duplicate original attachment path')
            with archive.open(entry) as stream:
                expected[path] = hashlib.file_digest(stream, 'sha256').hexdigest()
    require(expected, 'Expected original local attachments')
    raw = docker('exec', p['container'], 'find', '/root/.halo2/attachments', '-type', 'f',
                 '-exec', 'sha256sum', '-z', '{}', '+', binary=True)
    actual = {}
    for line in raw.split(b'\0'):
        if not line:
            continue
        require(len(line) > 66 and line[64:66] == b'  ', 'Unexpected file hash format')
        path = line[66:].decode('utf-8')
        require(path not in actual, 'Repeated restored file path')
        actual[path] = line[:64].decode('ascii')
    missing = sorted(expected.keys() - actual.keys())
    changed = sorted(path for path in expected.keys() & actual.keys() if expected[path] != actual[path])
    save(paths[0], {'expected': expected, 'actual': actual,
                    'missing': missing, 'changed': changed}, exclusive=True)
    summary = {'runId': run_id, 'recordedAt': stamp(), 'restoreState': record['state'], 'stage': label,
               'expectedLocalFiles': len(expected),
               'matchingSha256': len(expected) - len(missing) - len(changed),
               'missing': len(missing), 'changed': len(changed),
               'sourceSha256': digest(ARCHIVE), 'externalFilesNotFetched': True}
    save(paths[1], summary, exclusive=True)
    print(json.dumps(summary, ensure_ascii=False, indent=2), flush=True)
    require(not missing and not changed, 'Restored file differences require inspection')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('command', choices=('restore', 'readback', 'files'))
    parser.add_argument('--run-id', required=True)
    parser.add_argument('--stage', choices=('after-restore', 'after-restart'), default='after-restore')
    args = parser.parse_args()
    if args.command == 'restore':
        restore(args.run_id)
    elif args.command == 'readback':
        readback(args.run_id, args.stage)
    else:
        files(args.run_id, args.stage)


if __name__ == '__main__':
    main()
