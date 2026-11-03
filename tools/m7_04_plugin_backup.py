"""Ordinary QSL backup endpoints, bound to preserved M7-04 profiles and archive."""
import argparse
import hashlib
from pathlib import Path
import time
from urllib.parse import urlencode
from urllib.request import Request
import zipfile

import m7_04_env as env

ARCHIVE_DIR = env.directory('source') / 'plugin-backup'
ARCHIVE = ARCHIVE_DIR / 'backup.zip'


def digest(path):
    with path.open('rb') as source:
        return hashlib.file_digest(source, 'sha256').hexdigest()


def poll(client, job_id, expected, timeout=300):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        detail = client.call('GET', env.API + '/backups/' + job_id)
        state = detail['job']['state']
        if state in expected:
            return detail
        if state in ('FAILED', 'PAUSED'):
            env.write(env.directory(client.profile) / 'plugin-backup-last-failure.json', detail)
            raise RuntimeError('backup operation stopped: ' + state)
        time.sleep(.5)
    raise TimeoutError('backup operation still pending; preserve job and poll it')


def create():
    profile, p, _ = env.active()
    assert profile == 'source' and p['artifactKind'] == 'ordinary'
    client = env.client_for(profile)
    ARCHIVE_DIR.mkdir(exist_ok=True)
    job_path = ARCHIVE_DIR / 'job.json'
    if job_path.exists():
        job = env.read(job_path)
    else:
        job = client.call('POST', env.API + '/backups')
        env.write(job_path, job)
    detail = poll(client, job['id'], ('READY',))
    env.write(job_path, detail['job'])
    if not ARCHIVE.exists():
        env.target()
        request = Request(env.BASE + env.API + '/backups/' + job['id'] + '/download')
        with client.opener.open(request, timeout=300) as response, ARCHIVE.open('xb') as target:
            assert response.status == 200
            while chunk := response.read(65536):
                target.write(chunk)
    assert digest(ARCHIVE) == detail['job']['sha256']
    with zipfile.ZipFile(ARCHIVE) as archive:
        assert archive.testzip() is None
        entries = [{'path': item.filename, 'size': item.file_size} for item in archive.infolist()]
    result = {'sourceRunId': p['runId'], 'version': p['version'], 'sha256': digest(ARCHIVE),
              'bytes': ARCHIVE.stat().st_size, 'entries': entries, 'job': detail['job']}
    env.write(ARCHIVE_DIR / 'manifest.json', result)
    print('PASS ordinary plugin backup:', len(entries), 'archive entries,', result['bytes'], 'bytes')


def restore():
    profile, p, _ = env.active()
    assert profile == 'target', 'plugin recovery experiment uses only its dedicated target'
    manifest = env.read(ARCHIVE_DIR / 'manifest.json')
    assert manifest['sourceRunId'] == env.pointer('source')['runId']
    assert digest(ARCHIVE) == manifest['sha256']
    # Baseline native recovery must have preserved exact source account identities first.
    baseline = env.read(env.directory(profile) / 'native-restore-accounts-baseline.json')
    assert baseline['state'] == 'VERIFIED' and baseline['runId'] == p['runId']
    client = env.client_for(profile)
    state_path = env.directory(profile) / 'plugin-restore.json'
    if state_path.exists():
        result = env.read(state_path)
    else:
        overview = client.call('GET', env.API + '/backups')
        policy = next(row for row in overview['policies'] if row['name'] == 'default-policy')
        # This bounded verification fixture is small; the product streams its 1 GiB limit.
        assert ARCHIVE.stat().st_size < 16 * 1024 * 1024
        result = client.call('POST', env.API + '/backups/import?' + urlencode({'policyName': policy['name']}),
                            ARCHIVE.read_bytes(), media='application/zip')
        env.write(state_path, result)
    job_id = result.get('job', result)['id']
    current = poll(client, job_id, ('READY', 'COMPLETED'))
    if current['job']['state'] == 'READY':
        env.write(env.directory(profile) / 'plugin-preflight.json', current)
        assert current['preview']['detachAccounts'] is False, 'same-identity positive scenario unexpectedly detaches'
        assert not current['preview']['missingAttachments'], 'fixture files must be complete'
        client.call('POST', env.API + '/backups/' + job_id + '/restore',
                    {'detachAccounts': False, 'confirmMissingFiles': False})
        current = poll(client, job_id, ('COMPLETED',))
    env.write(state_path, current)
    print('PASS plugin restore:', current['job']['completed'], '/', current['job']['total'],
          'objects; all current account identities matched')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=['create', 'restore'])
    args = parser.parse_args()
    (create if args.mode == 'create' else restore)()
