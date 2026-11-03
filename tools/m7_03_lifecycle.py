"""Verify native plugin lifecycle on the active, restored 8094 target only.

Each mutation is marked before execution. An interrupted or failed mutation requires
manual investigation; this script never guesses whether it is safe to replay it.
"""
import argparse
from contextlib import redirect_stdout
import hashlib
import io
import json
import time
import traceback

import m7_03_backup_more as extra
import m7_03_backup_verify as fixture
import m7_03_restore_env as profiles

env = fixture.env
VERSION = '3.0.0-m7.3.2'
JAR = env.ROOT / 'build/libs/qsl-management-3.0.0-m7.3.2.jar'


def guard(name, run_id=None):
    actual, p = profiles.active()
    assert actual == name and name in ('target', 'h2') and env.BASE == 'http://127.0.0.1:8094'
    if run_id is not None:
        assert p['runId'] == run_id
    return p


def wait_disabled(admin, absent=False):
    deadline = time.monotonic() + 90
    while time.monotonic() < deadline:
        status, plugin = admin.raw('GET', env.PLUGIN)
        if absent and status == 404:
            return
        if not absent and status == 200 and not plugin['spec']['enabled'] and plugin.get('status', {}).get('phase') == 'DISABLED':
            return
        if status not in (200, 404):
            raise RuntimeError('unexpected plugin state HTTP status: ' + str(status))
        time.sleep(0.5)
    raise TimeoutError('plugin state did not converge')


def verify(name, run_id, admin):
    guard(name, run_id)
    env.ready(admin, VERSION)
    # The underlying verifiers compare retained original snapshots and attachment bytes.
    with redirect_stdout(io.StringIO()):
        fixture.verify(admin)
        extra.verify(admin)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--profile', required=True, choices=('target', 'h2'))
    args = parser.parse_args()
    path = fixture.PRIVATE / ('lifecycle-' + args.profile + '.json')
    error_path = fixture.PRIVATE / ('lifecycle-' + args.profile + '-error.txt')
    try:
        p = guard(args.profile)
        env.artifact(JAR)
        digest = hashlib.sha256(JAR.read_bytes()).hexdigest()
        restored = env.read(fixture.PRIVATE / ('restored-' + args.profile + '.json'))
        assert restored['job']['state'] == 'COMPLETED'
        if path.exists():
            state = env.read(path)
            assert state['runId'] == p['runId'] and state['profile'] == args.profile and state['jarSha256'] == digest
            assert state.get('inFlight') is None, 'previous mutation outcome unknown; inspect privately before any retry'
        else:
            state = {'profile': args.profile, 'runId': p['runId'], 'jarSha256': digest, 'done': [], 'inFlight': None}
            fixture.persist(path, state, exclusive=True)
        admin = env.Client(env.read(profiles.profile(args.profile) / 'credentials.json')['admin'])

        def stage(label, action, mutation=False):
            if label in state['done']:
                print(json.dumps({'stage': label, 'status': 'previously-passed'}), flush=True)
                return
            guard(args.profile, state['runId'])
            print(json.dumps({'stage': label, 'status': 'running'}), flush=True)
            if mutation:
                state['inFlight'] = label
                fixture.persist(path, state)
            action()
            state['done'].append(label)
            state['inFlight'] = None
            fixture.persist(path, state)
            print(json.dumps({'stage': label, 'status': 'passed'}), flush=True)

        def disable():
            admin.call('PUT', env.CONSOLE + '/plugins/qsl-management/plugin-state', {'enable': False})
            wait_disabled(admin)

        def enable():
            admin.call('PUT', env.CONSOLE + '/plugins/qsl-management/plugin-state', {'enable': True})
            env.ready(admin, VERSION)

        def uninstall():
            wait_disabled(admin)
            guard(args.profile, state['runId'])
            admin.call('DELETE', env.PLUGIN, expected=(200, 202))
            wait_disabled(admin, absent=True)

        def reinstall():
            status, _ = admin.raw('GET', env.PLUGIN)
            assert status == 404
            guard(args.profile, state['runId'])
            env.install(JAR)

        stage('verify-before', lambda: verify(args.profile, state['runId'], admin))
        stage('disable', disable, True)
        stage('enable', enable, True)
        stage('verify-after-enable', lambda: verify(args.profile, state['runId'], admin))
        stage('disable-for-uninstall', disable, True)
        stage('uninstall', uninstall, True)
        stage('reinstall-and-restart', reinstall, True)
        stage('verify-after-reinstall', lambda: verify(args.profile, state['runId'], admin))
        print(json.dumps({'passed': True, 'stages': len(state['done'])}), flush=True)
    except BaseException:
        fixture.PRIVATE.mkdir(parents=True, exist_ok=True)
        error_path.write_text(traceback.format_exc(), encoding='utf-8', newline='\n')
        print(json.dumps({'passed': False, 'errors': 1}), flush=True)
        raise SystemExit(1) from None


if __name__ == '__main__':
    main()
