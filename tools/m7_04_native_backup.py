"""Guarded Halo 2.23.2 native backup/restore for M7-04 on 8095.

Full responses and native ZIPs contain account data and remain under .dev.
No profile switching is performed. Restore requires a bound authorization file
for any nonempty target; create that file separately after reviewing the fixture.
API definitions: Halo v2.23.2 api/.../migration/{Backup,Constant}.java and
application/.../migration/{MigrationEndpoint,impl/MigrationServiceImpl}.java.
"""
import argparse
import base64
import json
from datetime import datetime, timezone
import hashlib
from pathlib import Path
import re
import secrets
import time
import urllib.error
import urllib.request
from urllib.parse import quote
import zipfile

import m7_04_env as env

BACKUPS = '/apis/migration.halo.run/v1alpha1/backups'
MIGRATION = '/apis/console.api.migration.halo.run/v1alpha1'


def stamp():
    return datetime.now(timezone.utc).isoformat()


def private_dir(label):
    assert re.fullmatch(r'[a-z0-9][a-z0-9-]{0,47}', label), 'invalid native backup label'
    return env.directory('source') / 'native-backups' / label


def save(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    env.write(path, value)


def sha256(path):
    digest = hashlib.sha256()
    with path.open('rb') as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b''):
            digest.update(chunk)
    return digest.hexdigest()


def guarded(profile, run_id):
    name, p, halo = env.active()
    assert name == profile and p['runId'] == run_id, 'active profile changed'
    return p, halo


def parse_archive(path):
    """Decode native ExtensionStore data without exposing protected QSL APIs.

    Return QSL objects keyed by (kind, name). The store version overrides the
    embedded metadata version, matching Halo JSONExtensionConverter.convertFrom.
    """
    with zipfile.ZipFile(path) as archive:
        assert archive.namelist().count('extensions.data') == 1, 'native extension archive missing/ambiguous'
        stores = json.loads(archive.read('extensions.data').decode('utf-8'))
    assert isinstance(stores, list), 'native ExtensionStore array required'
    result = {}
    for store in stores:
        assert isinstance(store, dict) and isinstance(store['name'], str)
        data = json.loads(base64.b64decode(store['data'], validate=True).decode('utf-8'))
        assert isinstance(data, dict), 'extension object required'
        if data.get('apiVersion', '').split('/')[0] != 'qsl-management-v3.bi1kbu.com':
            continue
        assert isinstance(store['version'], int), 'persisted store version required'
        kind, name = data['kind'], data['metadata']['name']
        assert isinstance(kind, str) and isinstance(name, str) and kind and name
        key = (kind, name)
        assert key not in result, 'duplicate QSL object in native archive'
        data['metadata']['version'] = store['version']
        result[key] = data
    return result


def qsl_counts(objects):
    """Count offline QSL objects returned by parse_archive or snapshot."""
    assert isinstance(objects, dict), 'offline snapshot object dictionary required'
    result = {}
    for (kind, name), value in objects.items():
        assert value['kind'] == kind and value['metadata']['name'] == name
        result[kind] = result.get(kind, 0) + 1
    return result


def backup(label, timeout=1800):
    """Create source-only native backup; return its private safe manifest dictionary."""
    profile, p, _ = env.active()
    assert profile == 'source', 'native backups must originate from preserved source'
    baseline_path = env.directory('source') / 'account-identities.json'
    assert baseline_path.is_file(), 'source account identity baseline required'
    return _capture(label, private_dir(label), profile, p, env.client_for(profile), timeout, True)


def snapshot(profile, label, timeout=1800, client=None):
    """Create a private native snapshot on the active validated M7-04 profile.

    Returns {(kind, name): full QSL object}. No profile switch or QSL API access.
    A restored target may pass a Client authenticated using source credentials.
    """
    name, p, _ = env.active()
    assert profile in env.PROFILES and profile == name, 'snapshot profile must be active'
    private_dir(label)  # Validate the same safe label syntax without creating a source folder.
    folder = env.directory(profile) / 'native-snapshots' / label
    _capture(label, folder, profile, p, client or env.client_for(profile), timeout, False)
    return parse_archive(folder / 'backup.zip')


def _capture(label, folder, profile, p, client, timeout, source_backup):
    folder.mkdir(parents=True, exist_ok=False)
    assert client.profile == profile and client.run_id == p['runId'], 'snapshot client differs'
    plugin = client.call('GET', env.PLUGIN)
    version = plugin['spec']['version']
    assert version == p['version'] and plugin.get('status', {}).get('phase') == 'STARTED'
    name = 'm704-native-' + label + '-' + secrets.token_hex(4)
    job = {'apiVersion': 'migration.halo.run/v1alpha1', 'kind': 'Backup',
           'metadata': {'name': name}, 'spec': {'format': 'zip'}}
    manifest = {'label': label, 'base': env.BASE, 'sourceProfile': profile,
                'sourceRunId': p['runId'], 'version': version, 'createdAt': stamp(),
                'backupName': name, 'state': 'REQUESTED'}
    if source_backup:
        manifest['accountBaselineSha256'] = sha256(env.directory('source') / 'account-identities.json')
    save(folder / 'manifest.json', manifest)
    guarded(profile, p['runId'])
    response = client.call('POST', BACKUPS, job, expected=(200, 201))
    save(folder / 'job.json', response)
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        guarded(profile, p['runId'])
        response = client.call('GET', BACKUPS + '/' + name)
        save(folder / 'job.json', response)
        phase = response.get('status', {}).get('phase')
        if phase == 'FAILED':
            manifest.update(state='FAILED', finishedAt=stamp())
            save(folder / 'manifest.json', manifest)
            raise RuntimeError('native backup failed; private job.json contains details')
        if phase == 'SUCCEEDED':
            break
        time.sleep(1)
    else:
        raise TimeoutError('native backup polling timed out; inspect private job.json')
    filename = response['status']['filename']
    assert Path(filename).name == filename and filename.endswith('.zip')
    path = folder / 'backup.zip'
    download = MIGRATION + '/backups/' + quote(name, safe='') + '/files/' + quote(filename, safe='')
    guarded(profile, p['runId'])
    request = urllib.request.Request(env.BASE + download,
        headers={'Accept': 'application/octet-stream', 'X-Requested-With': 'XMLHttpRequest'})
    with client.opener.open(request, timeout=120) as incoming, path.open('xb') as output:
        assert incoming.status == 200, 'native download failed'
        for chunk in iter(lambda: incoming.read(1024 * 1024), b''):
            output.write(chunk)
    assert path.stat().st_size == response['status']['size'], 'native ZIP size mismatch'
    with zipfile.ZipFile(path) as archive:
        entries = [{'name': entry.filename, 'bytes': entry.file_size,
                    'compressedBytes': entry.compress_size} for entry in archive.infolist()]
        assert 'extensions.data' in archive.namelist(), 'not a Halo native backup'
        assert archive.testzip() is None, 'native ZIP CRC failure'
    save(folder / 'zip-entries.json', entries)
    manifest.update(state='SUCCEEDED', filename=filename, zipSha256=sha256(path),
                    bytes=path.stat().st_size, entryCount=len(entries),
                    unpackedBytes=sum(entry['bytes'] for entry in entries), finishedAt=stamp())
    save(folder / 'manifest.json', manifest)
    print('PASS 8095 native backup:', label, manifest['bytes'], manifest['zipSha256'], flush=True)
    return manifest


def bound_backup(label):
    folder = private_dir(label)
    manifest = env.read(folder / 'manifest.json')
    source = env.pointer('source')
    assert manifest['label'] == label and manifest['base'] == env.BASE
    assert manifest['sourceProfile'] == 'source' and manifest['sourceRunId'] == source['runId']
    assert manifest['state'] == 'SUCCEEDED'
    assert manifest['accountBaselineSha256'] == sha256(env.directory('source') / 'account-identities.json')
    path = folder / 'backup.zip'
    assert path.stat().st_size == manifest['bytes'] and sha256(path) == manifest['zipSha256']
    job = env.read(folder / 'job.json')
    assert job['metadata']['name'] == manifest['backupName']
    assert job['status']['phase'] == 'SUCCEEDED' and job['status']['filename'] == manifest['filename']
    return manifest, path


def multipart(path, boundary):
    prefix = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; '
              'filename="backup.zip"\r\nContent-Type: application/zip\r\n\r\n').encode('ascii')
    suffix = f'\r\n--{boundary}--\r\n'.encode('ascii')

    def content():
        yield prefix
        with path.open('rb') as stream:
            yield from iter(lambda: stream.read(1024 * 1024), b'')
        yield suffix

    return content(), len(prefix) + path.stat().st_size + len(suffix)


def restore(label, stage='EMPTY', expected_run_id=None, timeout=1800):
    """Restore into current target/native only, restart, then verify fresh source login.

    VERSION_REPLAY requires target/native-restore-authorization.json containing:
    {"profile": ..., "runId": ..., "backupLabel": ..., "zipSha256": ...,
     "stage": "VERSION_REPLAY", "reason": "reviewed fixture scenario"}.
    No automatic restore retry is safe. A failed attempt stays recorded for review.
    """
    assert stage in ('EMPTY', 'VERSION_REPLAY')
    profile, p, halo = env.active()
    assert profile in ('target', 'native'), 'source restoration is forbidden'
    assert expected_run_id and p['runId'] == expected_run_id, 'explicit target run ID required'
    manifest, path = bound_backup(label)
    client = env.client_for(profile)
    counts = qsl_counts(snapshot(profile, 'before-' + label, timeout, client))
    if stage == 'EMPTY':
        assert not any(counts.values()), 'target contains QSL data; explicit replay stage required'
    else:
        authorization = env.read(env.directory(profile) / 'native-restore-authorization.json')
        for key, value in {'profile': profile, 'runId': p['runId'], 'backupLabel': label,
                           'zipSha256': manifest['zipSha256'], 'stage': stage}.items():
            assert authorization.get(key) == value, 'native restoration authorization differs'
        assert isinstance(authorization.get('reason'), str) and authorization['reason'].strip()
    record_path = env.directory(profile) / ('native-restore-' + label + '.json')
    assert not record_path.exists(), 'native restore attempt already recorded; inspect before retry'
    record = {'profile': profile, 'runId': p['runId'], 'backupLabel': label,
              'sourceRunId': manifest['sourceRunId'], 'zipSha256': manifest['zipSha256'],
              'stage': stage, 'beforeCounts': counts, 'startedAt': stamp(), 'state': 'UPLOADING',
              'beforeStartedAt': halo['State']['StartedAt']}
    save(record_path, record)
    guarded(profile, p['runId'])
    boundary = 'm704-native-' + secrets.token_hex(16)
    body, length = multipart(path, boundary)
    request = urllib.request.Request(env.BASE + MIGRATION + '/restorations', data=body,
        headers={'Content-Type': 'multipart/form-data; boundary=' + boundary,
                 'Content-Length': str(length), 'Accept': '*/*',
                 'X-Requested-With': 'XMLHttpRequest'}, method='POST')
    try:
        response_path = record_path.parent / ('native-restore-' + label + '-response.bin')
        try:
            with client.opener.open(request, timeout=timeout) as incoming:
                response_path.write_bytes(incoming.read())
                assert incoming.status == 200, 'native restoration did not succeed'
        except urllib.error.HTTPError as failure:
            response_path.write_bytes(failure.read())
            raise RuntimeError('native restoration HTTP failure; see private response') from None
        record.update(state='RESTORED_RESTART_PENDING', restoredAt=stamp())
        save(record_path, record)
        guarded(profile, p['runId'])
        env.docker('restart', '-t', '30', p['container'])
        _, after = guarded(profile, p['runId'])
        assert after['State']['StartedAt'] != record['beforeStartedAt'], 'actual restart not observed'
        env.health()
        source_user = env.read(env.directory('source') / 'credentials.json')['admin']
        # Discard old sessions so source credentials must authenticate against restored users.
        restored = env.Client(profile=profile)
        restored.user = source_user
        import http.cookiejar
        restored.jar = http.cookiejar.LWPCookieJar(str(env.directory(profile) / ('native-' + label + '.cookies')))
        restored.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(restored.jar), env.NoRedirect())
        restored.login()
        env.ready(restored, manifest['version'])
        baseline = env.read(env.directory('source') / 'account-identities.json')['admin']
        user = restored.call('GET', '/api/v1alpha1/users/' + quote(source_user['name'], safe=''))
        assert user['metadata']['creationTimestamp'] == baseline['createdAt'], 'restored account identity differs'
        record.update(state='VERIFIED', finishedAt=stamp(), afterStartedAt=after['State']['StartedAt'],
                      sourceLoginVerified=True, version=manifest['version'], afterCounts=qsl_counts(snapshot(profile, 'after-' + label, timeout, restored)))
        save(record_path, record)
        # Native restore replaces target accounts; subsequent clients must use the verified source identity.
        credentials_path = env.directory(profile) / 'credentials.json'
        original_credentials = credentials_path.with_name('credentials-before-native-restore.json')
        assert not original_credentials.exists(), 'target credentials already transitioned'
        original_credentials.write_bytes(credentials_path.read_bytes())
        credentials_path.write_bytes((env.directory('source') / 'credentials.json').read_bytes())
    except Exception as failure:
        record.update(state='FAILED', failureType=type(failure).__name__, failedAt=stamp())
        save(record_path, record)
        raise RuntimeError('native restoration failed; inspect private restore record and server logs') from None
    print('PASS 8095 native restore and actual restart:', profile, label, flush=True)
    return record


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=('backup', 'snapshot', 'restore'))
    parser.add_argument('label')
    parser.add_argument('--stage', choices=('EMPTY', 'VERSION_REPLAY'), default='EMPTY')
    parser.add_argument('--expected-run-id')
    parser.add_argument('--profile', choices=env.PROFILES)
    args = parser.parse_args()
    if args.mode == 'backup':
        assert args.stage == 'EMPTY' and args.expected_run_id is None
        backup(args.label)
    elif args.mode == 'snapshot':
        assert args.profile and args.expected_run_id is None and args.stage == 'EMPTY'
        snapshot(args.profile, args.label)
    else:
        assert args.profile is None
        restore(args.label, args.stage, args.expected_run_id)


if __name__ == '__main__':
    main()
