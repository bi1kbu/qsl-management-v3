"""Run stock-only fault probes on the isolated FUT-08 site, then finish saved audits after restart."""

import secrets
import sys
from datetime import datetime, timezone
from fut08_env import API, CONSOLE, PRIVATE, CREDENTIALS, Client, read, target, write


def verify():
    environment, _ = target()
    assert environment.get('probe') and environment['version'] == '3.0.0-rc.30'
    credentials = read(CREDENTIALS)
    admin = Client(credentials['admin'])
    username = 'm701-probe-owner'
    status, _ = admin.raw('GET', '/api/v1alpha1/users/' + username)
    assert status in (200, 404)
    if 'stockOwner' not in credentials:
        assert status == 404, 'Refusing to take over an unrecorded account'
        credentials['stockOwner'] = {'name': username, 'password': 'Fut08!' + secrets.token_hex(20)}
        write(CREDENTIALS, credentials)
    if status == 404:
        admin.call('POST', CONSOLE + '/users', {**credentials['stockOwner'], 'displayName': '库存核验管理员',
            'email': username + '@example.invalid', 'roles': ['qsl-management-callsign-admin']}, expected=(200, 201))
    Client(credentials['stockOwner'])
    status, result = admin.raw('POST', '/apis/console.api.qslstockprobe.halo.run/v1alpha1/verify', timeout=240)
    write(PRIVATE / 'stock-probe-results.json', result)
    assert status == 200 and result['passed'], 'Stock probe failed; inspect private result file'
    assert len(result['checks']) == 17 and all(item['passed'] for item in result['checks'])
    print('PASS real Halo stock probe:', len(result['checks']), 'checks')


def complete():
    environment, _ = target()
    assert not environment.get('probe') and environment['version'] == '3.0.0-rc.30'
    source = read(PRIVATE / 'stock-probe-results.json')
    fixture = next(item['evidence'] for item in source['checks'] if item['name'] == 'restart-pending-stock-fixture')
    owner = Client(read(CREDENTIALS)['stockOwner'])
    scope = API + '/instances/' + fixture['callsignId']
    pending = owner.call('GET', scope + '/carddesigns/audit-pending')
    assert pending['total'] == 2
    for name in ('design', 'quantityUpdate'):
        original = fixture[name]
        result = owner.call('POST', scope + '/carddesigns/' + original['objectId'] + '/retry-audit')
        assert not result['auditPending']
        logs = owner.call('GET', scope + '/audit?date=' + original['eventDate']
                          + '&objectId=' + original['objectId'])
        entries = [item for item in logs['items'] if item['id'] == original['eventId']]
        assert len(entries) == 1
        event = entries[0]
        assert event['actor'] == original['actor'] and event['occurredAt'] == original['occurredAt']
    assert owner.call('GET', scope + '/carddesigns/audit-pending')['total'] == 0
    inventory = owner.call('GET', scope + '/stock-summary?cardDesignId=' + fixture['quantityDesignId'])['items'][0]
    assert (inventory['totalQuantity'], inventory['occupied'], inventory['available'], inventory['creatable']) == (18, 1, 17, 17)
    write(PRIVATE / 'stock-probe-restart.json', {'at': datetime.now(timezone.utc).isoformat(),
        'passed': True, 'scope': fixture['callsignId'], 'stock': inventory, 'audits': 2})
    print('PASS actual restart: two saved audits, original identity/time, persisted design-only stock')


if __name__ == '__main__':
    if len(sys.argv) != 2 or sys.argv[1] not in ('verify', 'complete'):
        raise SystemExit('usage: fut08_stock_probe.py verify|complete')
    (verify if sys.argv[1] == 'verify' else complete)()
