"""Restart only the guarded 8094 MySQL target during an existing QSL restore."""
import json
import time

import m7_03_backup_run as run
import m7_03_restore_env as profiles


def main():
    client = run.fixtures.client_for('target')
    job_id = run.env.read(run.prepared_path('target'))['job']['id']
    deadline = time.monotonic() + 180
    while time.monotonic() < deadline:
        job = client.call('GET', run.env.API + '/backups/' + job_id)['job']
        if job['state'] == 'RESTORING' and 32 <= job['completed'] < job['total']:
            break
        assert job['state'] not in ('COMPLETED', 'FAILED', 'PAUSED'), 'restore did not reach interruptible progress'
        time.sleep(0.1)
    else:
        raise TimeoutError('restore was not started')
    p = profiles.validate_profile(profiles.RESTORE, True)
    run.env.docker('restart', '-t', '30', p['container'])
    run.env.health()
    client = run.fixtures.client_for('target')
    deadline = time.monotonic() + 120
    while time.monotonic() < deadline:
        status, detail = client.raw('GET', run.env.API + '/backups/' + job_id)
        if status == 200 and detail['job']['state'] == 'PAUSED':
            break
        time.sleep(0.5)
    else:
        raise TimeoutError('restore maintenance did not recover after restart')
    paused = detail['job']
    assert 0 < paused['completed'] < paused['total']
    assert client.raw('GET', run.env.API + '/instances')[0] == 503
    assert client.raw('GET', '/apis/qsl-management-v3.bi1kbu.com/v1alpha1/callsigninstances')[0] == 403
    result = {'beforeRestart': run.safe_report(job), 'afterRestart': run.safe_report(paused),
              'businessDuringMaintenance': 503, 'rawStorageDuringMaintenance': 403,
              'profile': 'target', 'runId': p['runId']}
    run.fixtures.persist(run.PRIVATE / 'interrupted-target.json', result, exclusive=True)
    print(json.dumps(result))


if __name__ == '__main__':
    main()
