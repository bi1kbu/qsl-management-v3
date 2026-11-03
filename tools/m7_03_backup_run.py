"""Exercise QSL's ordinary backup endpoints on explicitly guarded 8094 profiles.

Archive bytes and API responses stay under the ignored verification directory.
This tool never reads SQL tables, copies database volumes or clears business data.
"""
import argparse
import hashlib
import json
from pathlib import Path
import time
from urllib.parse import urlencode
from urllib.request import Request

import m7_03_backup_verify as fixtures

env = fixtures.env
PRIVATE = fixtures.PRIVATE
SOURCE = PRIVATE / 'backup-source.json'
ZIP = PRIVATE / 'qsl-source.zip'


def safe_report(job):
    return {k: job.get(k) for k in ('kind', 'state', 'completed', 'total', 'size', 'detachAccounts')}


def poll(client, job_id, expected, timeout=600):
    until = time.monotonic() + timeout
    previous = None
    while time.monotonic() < until:
        detail = client.call('GET', env.API + '/backups/' + job_id)
        job = detail['job']
        if job['state'] in expected:
            return detail
        if job['state'] in ('FAILED', 'PAUSED'):
            fixtures.persist(PRIVATE / 'last-backup-failure.json', detail)
            raise RuntimeError('job stopped; details saved privately: ' + job['state'])
        current = (job['state'], job['completed'] // 128)
        if current != previous:
            print(json.dumps(safe_report(job)), flush=True)
            previous = current
        time.sleep(0.5)
    raise TimeoutError('job not finished; continue polling the existing job')


def backup(client):
    if SOURCE.exists():
        info = env.read(SOURCE)
    else:
        info = client.call('POST', env.API + '/backups')
        fixtures.persist(SOURCE, info, exclusive=True)
    detail = poll(client, info['id'], ('READY',))
    fixtures.persist(SOURCE, detail['job'])
    if not ZIP.exists():
        request = Request(env.BASE + env.API + '/backups/' + info['id'] + '/download')
        with client.opener.open(request, timeout=300) as response, ZIP.open('xb') as target:
            assert response.status == 200
            while chunk := response.read(65536):
                target.write(chunk)
    with ZIP.open('rb') as source:
        assert hashlib.file_digest(source, 'sha256').hexdigest() == detail['job']['sha256']
    print(json.dumps({'operation': 'backup', **safe_report(detail['job']), 'sha256': detail['job']['sha256']}))


def prepared_path(profile):
    return PRIVATE / ('restore-' + profile + '.json')


def prepare(client, profile):
    saved = prepared_path(profile)
    if saved.exists():
        info = env.read(saved)
    else:
        overview = client.call('GET', env.API + '/backups')
        policy = next(p for p in overview['policies'] if p['name'] == 'default-policy')
        # The generated test archive is small; product upload itself remains streamed.
        info = client.call('POST', env.API + '/backups/import?' + urlencode({'policyName': policy['name']}),
                           ZIP.read_bytes(), media='application/zip')
        fixtures.persist(saved, info, exclusive=True)
    detail = poll(client, info.get('job', info)['id'], ('READY',))
    fixtures.persist(saved, detail)
    assert detail['preview']['detachAccounts'] is True, 'new Halo account identities must not inherit bindings'
    print(json.dumps({'operation': 'preflight', 'recordCount': detail['preview']['recordCount'],
                      'fileCount': detail['preview']['fileCount'],
                      'missingCount': len(detail['preview']['missingAttachments']), 'detachAccounts': True}))


def restore(client, profile, wait):
    detail = env.read(prepared_path(profile))
    job_id = detail['job']['id']
    current = client.call('GET', env.API + '/backups/' + job_id)
    if current['job']['state'] == 'READY':
        current = {'job': client.call('POST', env.API + '/backups/' + job_id + '/restore', {
            'detachAccounts': detail['preview']['detachAccounts'], 'confirmMissingFiles': True})}
    elif current['job']['state'] == 'PAUSED':
        current = {'job': client.call('POST', env.API + '/backups/' + job_id + '/continue')}
    else:
        assert current['job']['state'] in ('RESTORING', 'COMPLETED')
    if wait:
        current = poll(client, job_id, ('COMPLETED',))
        fixtures.persist(PRIVATE / ('restored-' + profile + '.json'), current)
    print(json.dumps({'operation': 'restore', **safe_report(current['job'])}))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=('backup', 'prepare', 'restore', 'start-restore', 'status'))
    parser.add_argument('--profile', required=True, choices=('source', 'target', 'h2'))
    args = parser.parse_args()
    if args.mode == 'backup':
        assert args.profile == 'source'
    elif args.mode != 'status':
        assert args.profile != 'source'
    client = fixtures.client_for(args.profile)
    if args.mode == 'backup': backup(client)
    elif args.mode == 'prepare': prepare(client, args.profile)
    elif args.mode in ('restore', 'start-restore'): restore(client, args.profile, args.mode == 'restore')
    else:
        result = client.call('GET', env.API + '/backups')
        print(json.dumps({'maintaining': result['maintaining'], 'jobs': [safe_report(j) for j in result['jobs']]}))


if __name__ == '__main__':
    main()
