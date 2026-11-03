"""Verify post-restore maintenance on the explicitly selected 8094 target or h2 profile."""
import argparse
import json
import secrets
import traceback
import uuid
from urllib.parse import urlencode

import m7_03_backup_run as run
import m7_03_restore_env as profiles

env = run.env
fixtures = run.fixtures
PRIVATE = fixtures.PRIVATE


def guard(name):
    manifest = profiles.load_manifest()
    assert manifest['active'] == name and name in ('target', 'h2')
    p = profiles.validate_profile(profiles.profile(name), True)
    profiles.check_run(manifest, name, p)
    profiles.configure(profiles.profile(name))
    return p


def report_path(name, mode):
    return PRIVATE / ('maintenance-' + name + '-' + mode + '.json')


def permissions(name, admin):
    p = guard(name)
    path = report_path(name, 'permissions')
    if path.exists():
        saved = env.read(path)
        assert saved['runId'] == p['runId']
    else:
        saved = {'runId': p['runId'], 'user': {'name': 'm703-low-' + secrets.token_hex(5),
                 'password': 'M703!' + secrets.token_hex(20)}}
        fixtures.persist(path, saved, exclusive=True)
    user = saved['user']
    status = admin.raw('GET', '/api/v1alpha1/users/' + user['name'])[0]
    if status == 404:
        assert not saved.get('creationStarted'), 'user creation outcome unknown; inspect before retry'
        saved['creationStarted'] = True
        fixtures.persist(path, saved)
        guard(name)
        admin.call('POST', env.CONSOLE + '/users', {**user, 'displayName': user['name'],
            'email': user['name'] + '@example.invalid', 'roles': ['qsl-management-operator']}, expected=(200, 201))
    else:
        assert status == 200 and saved.get('creationStarted')
    guard(name)
    low = env.Client(user)
    denied = []
    for client, acceptable in ((env.Client(), (401, 403, 302)), (low, (401, 403))):
        for method, endpoint, data, media in (
            ('GET', '/backups', None, 'application/json'),
            ('POST', '/backups', None, 'application/json'),
            ('POST', '/backups/import?policyName=default-policy', b'x', 'application/zip')):
            guard(name)
            status, _ = client.raw(method, env.API + endpoint, data, media=media)
            assert status in acceptable, f'unexpected authorization response {status}'
            denied.append(status)
    saved['statuses'] = denied
    fixtures.persist(path, saved)
    return {'checks': len(denied)}


def nonempty(name, admin):
    p = guard(name)
    fixture = env.read(fixtures.FIXTURE)
    before = fixtures.collect(admin, fixture)
    assert before['values'] and before['files']
    guard(name)
    status, response = admin.raw('POST', env.API + '/backups/import?' + urlencode({'policyName': 'default-policy'}),
                                 run.ZIP.read_bytes(), media='application/zip')
    assert status == 409 and isinstance(response, dict)
    assert '目标已有QSL业务数据' in str(response), 'unexpected rejection reason'
    after = fixtures.collect(admin, fixture)
    assert before == after, 'fixture business data or attachment bytes changed'
    fixtures.persist(report_path(name, 'nonempty'), {'runId': p['runId'], 'status': status,
        'response': response, 'before': before, 'after': after})
    return {'checks': 2, 'resources': len(before['values']), 'files': len(before['files'])}


def cleanup(name, admin):
    p = guard(name)
    saved = env.read(PRIVATE / ('restored-' + name + '.json'))
    job = saved['job']
    current = admin.call('GET', env.API + '/backups/' + job['id'])['job']
    assert current['id'] == job['id'] and current['state'] in ('COMPLETED', 'CLEANED')
    fixture = env.read(fixtures.FIXTURE)
    expected = {k: v['sha256'] for k, v in fixture['files'].items()}
    before = fixtures.collect(admin, fixture)
    assert before['files'] == expected and expected
    if current['state'] == 'COMPLETED':
        guard(name)
        current = admin.call('DELETE', env.API + '/backups/' + job['id'] + '/files')
    assert current['state'] == 'CLEANED'
    after = fixtures.collect(admin, fixture)
    assert before == after and after['files'] == expected
    fixtures.persist(report_path(name, 'cleanup'), {'runId': p['runId'], 'job': current,
        'before': before, 'after': after})
    return {'checks': 2, 'files': len(expected)}


def sequence(name, admin):
    p = guard(name)
    path = report_path(name, 'sequence')
    fixture = env.read(fixtures.FIXTURE)
    scope = env.API + '/instances/' + fixture['callsignId'] + '/received-items'
    if path.exists():
        saved = env.read(path)
        assert saved['runId'] == p['runId']
    else:
        rows = []
        for deleted in ('false', 'true'):
            page = 1
            while True:
                result = admin.call('GET', scope + '?' + urlencode({'deleted': deleted, 'page': page, 'size': 100}))
                rows.extend(result['items'])
                if page * 100 >= result['total']:
                    break
                page += 1
        assert rows, 'expected restored received items'
        saved = {'runId': p['runId'], 'expectedSequence': max(row['sequence'] for row in rows) + 1,
                 'command': {'requestId': str(uuid.uuid4()), 'fields': {'kind': 'OTHER',
                 'receivedDate': '2026-11-02', 'name': '恢复后续号验证', 'note': 'M7-03 验收'}, 'images': []}}
        fixtures.persist(path, saved, exclusive=True)
    guard(name)
    issued = admin.call('POST', scope, saved['command'], expected=(200, 201))
    assert issued['sequence'] == saved['expectedSequence']
    assert issued['number'] == 'R-' + str(saved['expectedSequence']).zfill(6)
    saved['result'] = issued
    fixtures.persist(path, saved)
    return {'checks': 2}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=('permissions', 'nonempty', 'cleanup', 'sequence'))
    parser.add_argument('--profile', required=True, choices=('target', 'h2'))
    args = parser.parse_args()
    try:
        p = guard(args.profile)
        restored = env.read(PRIVATE / ('restored-' + args.profile + '.json'))
        assert restored['job']['state'] == 'COMPLETED'
        admin = env.Client(env.read(profiles.profile(args.profile) / 'credentials.json')['admin'])
        result = globals()[args.mode](args.profile, admin)
    except Exception:
        PRIVATE.mkdir(parents=True, exist_ok=True)
        (PRIVATE / ('maintenance-' + args.profile + '-error.txt')).write_text(
            traceback.format_exc(), encoding='utf-8', newline='\n')
        print(json.dumps({'passed': False, 'errors': 1}))
        raise SystemExit(1) from None
    print(json.dumps({'passed': True, **result}))


if __name__ == '__main__':
    main()
