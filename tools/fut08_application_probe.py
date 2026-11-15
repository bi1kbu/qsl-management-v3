"""Verify application reservations and real cards on the isolated 8096 instance only."""

import sys
from datetime import datetime, timezone
from fut08_env import API, PRIVATE, CREDENTIALS, Client, read, target, write


def verify():
    environment, _ = target()
    assert environment.get('probe') and environment['version'] == '3.0.0-rc.30'
    admin = Client(read(CREDENTIALS)['admin'])
    status, result = admin.raw('POST', '/apis/console.api.qslfut08applicationprobe.halo.run/v1alpha1/verify', timeout=240)
    write(PRIVATE / 'application-probe-results.json', result)
    assert status == 200 and result['passed'], 'Application probe failed; inspect private result file'
    assert len(result['checks']) == 5 and all(item['passed'] for item in result['checks'])
    print('PASS real Halo application probe: 5 scenarios')


def readback():
    environment, _ = target()
    assert not environment.get('probe') and environment['version'] == '3.0.0-rc.30'
    previous = read(PRIVATE / 'application-probe-results.json')
    assert previous['passed'] and len(previous['checks']) == 5
    admin = Client(read(CREDENTIALS)['admin'])
    checks = []
    for check in previous['checks']:
        fixture = check['evidence']
        scope = API + '/instances/' + fixture['callsignId']
        status, detail = admin.raw('GET', scope + '/applications/' + fixture['applicationId'])
        if check['name'] == 'empty-quota-rejects-submission':
            assert status == 404
        else:
            assert status == 200
            if 'cardId' in fixture:
                assert detail['summary']['state'] == 'COMPLETED'
                build = admin.call('GET', scope + '/applications/' + fixture['applicationId'] + '/build')
                assert build['state'] == 'COMPLETED' and build['runner'] == fixture['runner']
                assert len(build['items']) == 1 and build['items'][0]['result']['cardId'] == fixture['cardId']
                card = admin.call('GET', scope + '/cards/' + fixture['cardId'])
                assert card['cardDesignId'] == fixture['cardDesignId']
            else:
                assert detail['summary']['state'] == 'REJECTED'
                assert detail['decision']['reason'] == '数据发生变化系统自动拒绝，需重新发起申请'
        inventory = admin.call('GET', scope + '/stock-summary?cardDesignId=' + fixture['cardDesignId'])['items'][0]
        original = fixture['inventory']
        for key in ('totalQuantity', 'occupied', 'reserved', 'available'):
            assert inventory[key] == original[key]
        checks.append({'name': check['name'], 'passed': True})
    write(PRIVATE / 'application-probe-readback.json', {'at': datetime.now(timezone.utc).isoformat(), 'passed': True, 'checks': checks})
    print('PASS ordinary package restart: application states, per-card results and stock for 5 scenarios')


if __name__ == '__main__':
    if len(sys.argv) != 2 or sys.argv[1] not in ('verify', 'readback'):
        raise SystemExit('usage: fut08_application_probe.py verify|readback')
    (verify if sys.argv[1] == 'verify' else readback)()
