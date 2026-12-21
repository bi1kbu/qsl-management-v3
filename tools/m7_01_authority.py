"""Native account lifecycle and instance handover on fresh 8092 accounts only."""

from datetime import datetime, timezone
import secrets
import time

from m0_smoke import API, CONSOLE, ROOT, SESSIONS, request
from m6_05_lifecycle import target, wait_plugin
from m6_05_recovery import TARGET, actors, key, write
from m7_01_platform import VERSION


def run():
    target()
    wait_plugin(True, VERSION)
    admin, _ = actors()
    stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')
    folder = ROOT / '.dev/m7-01' / ('authority-' + stamp)
    folder.mkdir(parents=True, exist_ok=False)
    users = {label: {'name': 'm701-auth-' + label + '-' + secrets.token_hex(5),
                     'password': 'M701!' + secrets.token_hex(16)} for label in ('old', 'new', 'operator')}
    write(folder / 'users.json', users)
    checks, trace, completed = [], [], False

    def check(condition, label):
        checks.append({'check': label, 'passed': bool(condition)})
        assert condition, label
        print('PASS:', label, flush=True)

    def call(method, path, body=None, actor=None, expected=(200,), label='native authority request'):
        status, value = request(method, path, body, user=actor or admin, base=TARGET)
        trace.append({'method': method, 'path': path, 'status': status, 'response': value})
        check(status in expected, label + ': HTTP ' + str(status))
        return value

    def fresh_session(user):
        SESSIONS.pop((TARGET, user['name']), None)
        (ROOT / '.dev' / ('m0-restore-' + user['name'] + '.cookies')).unlink(missing_ok=True)

    def create_user(label):
        user = users[label]
        return call('POST', CONSOLE + '/users', {**user, 'displayName': user['name'],
                    'email': user['name'] + '@example.invalid',
                    'roles': ['qsl-management-operator' if label == 'operator' else 'qsl-management-callsign-admin']},
                    expected=(200, 201), label='create dedicated ' + label + ' account')

    def change_roles(user, roles):
        call('POST', CONSOLE + '/users/' + user['name'] + '/permissions', {'roles': roles},
             label='change dedicated native role')
        fresh_session(user)
        time.sleep(2)  # Halo asynchronously revokes sessions after a native role update.

    def assign(instance_id, user):
        path = API + '/instance-governance/' + instance_id
        before = call('GET', path)
        selected = call('POST', path + '/owner-target', {'username': user['name']})
        return call('PUT', path + '/owner', {'version': before['version'], 'username': user['name'],
                    'accountCreatedAt': selected['accountCreatedAt']}, label='explicit current-identity handover')

    try:
        for label in users:
            create_user(label)
        old, new, operator = [users[label] for label in ('old', 'new', 'operator')]
        instances = [call('POST', API + '/instances', {'requestId': key(), 'callsign': 'BI1M7AUTH' + suffix}, actor,
                          (201,), 'create dedicated instance ' + suffix)
                     for suffix, actor in [('A', old), ('B', new), ('C', old)]]
        a, b, c = [API + '/instances/' + row['callsignId'] for row in instances]
        qso = call('POST', a + '/qsos', {'requestId': key(), 'qsoDate': '2026-11-01', 'timeOn': '10:15:00',
                    'stationCallsign': 'BI1M7AUTHA', 'call': 'BG1M7AUTH', 'mode': 'SSB', 'band': '20m',
                    'myCity': '北京', 'qth': '天津'}, old, (201,), 'create immutable handover business reference')
        grant = call('POST', a + '/grants', {'requestId': key(), 'username': operator['name'],
                     'p01': 'OPERATE', 'p02': 'OPERATE', 'p03': 'OPERATE'}, old, (201,), 'grant native operator')
        call('GET', a, actor=operator, label='existing operator session has access')
        change_roles(operator, [])
        call('GET', a, actor=operator, expected=(403,), label='loss of operator role suspends sharing')
        change_roles(operator, ['qsl-management-operator'])
        call('GET', a, actor=operator, label='restoring operator role resumes active sharing')
        restored = next(row for row in call('GET', a + '/grants', actor=old)['items'] if row['grantId'] == grant['grantId'])
        check(restored['effective'] and restored['version'] == grant['version'],
              'restoring the same QSL group does not require a grant update')
        call('PUT', a + '/grants/' + grant['grantId'], {'version': grant['version'], 'active': False,
             'p01': 'OPERATE', 'p02': 'OPERATE', 'p03': 'OPERATE'}, old, label='owner revokes sharing')
        call('GET', a, actor=operator, expected=(403,), label='revoked sharing denied in existing login session')
        change_roles(operator, [])
        change_roles(operator, ['qsl-management-operator'])
        call('GET', a, actor=operator, expected=(403,), label='role restoration cannot reactivate an explicit revocation')
        grant = next(row for row in call('GET', a + '/grants', actor=old)['items'] if row['grantId'] == grant['grantId'])
        call('PUT', a + '/grants/' + grant['grantId'], {'version': grant['version'], 'active': True,
             'p01': 'OPERATE', 'p02': 'OPERATE', 'p03': 'OPERATE'}, old)
        change_roles(old, ['qsl-management-operator'])
        call('GET', a, actor=old, expected=(403,), label='owner downgrade suspends implicit rights')
        call('GET', a, actor=operator, label='independent collaborator survives owner downgrade')
        change_roles(old, ['qsl-management-callsign-admin'])
        check(call('GET', a, actor=old)['permissions']['manageGrants'], 'restored owner role resumes ownership')
        security = '/apis/console.api.security.halo.run/v1alpha1/users/' + old['name']
        call('POST', security + '/disable', expected=(200, 204), label='disable only dedicated owner')
        call('GET', a, actor=old, expected=(401, 403), label='disabled owner existing session denied')
        call('GET', a, actor=operator, label='collaborator remains valid while owner disabled')
        call('POST', security + '/enable', expected=(200, 204), label='reenable dedicated owner')
        fresh_session(old)
        call('GET', a, actor=old, label='enabled owner access restored')
        assigned = assign(instances[0]['callsignId'], new)
        check(assigned['callsignId'] == instances[0]['callsignId'] and assigned['ownerUsername'] == new['name'],
              'handover preserves instance ID and names the current owner')
        call('GET', a, actor=old, expected=(403,), label='previous owner loses ownership access')
        call('GET', a, actor=operator, expected=(403,), label='handover revokes all previous sharing')
        call('GET', b, actor=new, label='new owner retains original independent instance')
        check(call('GET', a + '/qsos/' + qso['qsoId'], actor=new) == qso,
              'handover preserves QSO content, original creator, timestamps and version')
        call('GET', b + '/qsos/' + qso['qsoId'], expected=(404,), label='superuser cannot read QSO through another instance')
        call('PUT', b + '/qsos/' + qso['qsoId'], {**qso, 'callsignId': instances[1]['callsignId']},
             expected=(404,), label='superuser cannot migrate QSO by changing path and submitted instance')
        identity = call('GET', '/api/v1alpha1/users/' + old['name'])['metadata']['creationTimestamp']
        call('DELETE', '/api/v1alpha1/users/' + old['name'], expected=(200, 202, 204), label='delete dedicated owner account')
        deadline = time.monotonic() + 30
        while time.monotonic() < deadline:
            status, _ = request('GET', '/api/v1alpha1/users/' + old['name'], user=admin, base=TARGET)
            if status == 404:
                break
            assert status == 200
            time.sleep(0.5)
        check(status == 404, 'native deletion completed before same-name recreation')
        create_user('old')
        fresh_session(old)
        check(call('GET', '/api/v1alpha1/users/' + old['name'])['metadata']['creationTimestamp'] != identity,
              'same-name recreation has a different native account identity')
        call('GET', c, actor=old, expected=(403,), label='same-name new account cannot inherit old instance')
        assign(instances[2]['callsignId'], old)
        call('GET', c, actor=old, label='explicit rebind allows new account identity')
        completed = True
    finally:
        write(folder / 'http.json', trace)
        passed = completed and all(row['passed'] for row in checks)
        write(ROOT / 'docs/delivery/evidence' / ('m7-01-authority-' + stamp + '.json'),
              {'base': TARGET, 'version': VERSION, 'passed': passed, 'checks': checks})
        print('M701 authority:', len(checks), 'PASS' if passed else 'FAIL', flush=True)


if __name__ == '__main__':
    run()
