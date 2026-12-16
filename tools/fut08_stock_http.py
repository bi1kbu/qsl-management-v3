"""Exercise design-only stock through ordinary APIs on the recorded 8096 test site."""

import json
import sys
import uuid
from datetime import datetime, timezone
from fut08_env import API, PRIVATE, CREDENTIALS, Client, read, target, write


def verify():
    environment, _ = target()
    assert environment.get('version') == '3.0.0-rc.29' and not environment.get('probe')
    admin = Client(read(CREDENTIALS)['admin'])
    checks = []

    def check(name, condition):
        assert condition, name
        checks.append(name)

    def key():
        return str(uuid.uuid4())

    instance = admin.call('POST', API + '/instances',
                          {'requestId': key(), 'callsign': 'BI1TST'}, expected=(201,))
    scope = API + '/instances/' + instance['callsignId']
    design_input = {'requestId': key(), 'name': '无批次库存核验', 'usages': {'qsl': True, 'eyeballOnline': True, 'eyeballOffline': True},
                    'designVersion': '测试版', 'enabled': True, 'qsoCapacity': 2, 'totalQuantity': 3}
    design = admin.call('POST', scope + '/carddesigns', design_input, expected=(201,))
    design_path = scope + '/carddesigns/' + design['cardDesignId']
    check('卡款仅维护总量', design['totalQuantity'] == 3 and 'batchId' not in design)

    def stock(occupied, available):
        current = admin.call('GET', scope + '/stock-summary?cardDesignId=' + design['cardDesignId'])['items'][0]
        check('派生库存 ' + str((occupied, available)),
              (current['totalQuantity'], current['occupied'], current['reserved'], current['available'],
               current['creatable'], current['anomaly']) == (3, occupied, 0, available, available, False))
        return current

    qsos = []
    for number in range(5):
        value = admin.call('POST', scope + '/qsos', {'requestId': key(), 'qsoDate': '2026-11-11',
            'timeOn': f'08:{number:02}:00', 'stationCallsign': 'BI1TST', 'call': 'BG1TST',
            'mode': 'SSB', 'band': '20m', 'freq': '14.25', 'myCity': '北京', 'qth': '上海',
            'activityId': instance['defaultActivity']['activityId']}, expected=(201,))
        qsos.append(value)

    def command(selected):
        return {'requestId': key(), 'cardDesignId': design['cardDesignId'],
                'designVersion': design['version'], 'qsoIds': [q['qsoId'] for q in selected],
                'qsoVersions': {q['qsoId']: q['version'] for q in selected}}

    def create(selected):
        payload = command(selected)
        card = admin.call('POST', scope + '/cards', payload, expected=(201,))
        check('Card不含库存批次', 'batchId' not in card and card['cardDesignId'] == design['cardDesignId'])
        replay = admin.call('POST', scope + '/cards', payload, expected=(201,))
        check('同一命令不重复建卡', replay['cardId'] == card['cardId'])
        return card

    def action(card, name, extra=None):
        return admin.call('POST', scope + '/cards/' + card['cardId'] + '/' + name,
                          {'version': card['version'], **(extra or {})})

    stock(0, 3)
    first = create(qsos[:1])
    stock(1, 2)
    first = action(first, 'soft-delete')
    stock(1, 2)
    update = {k: design_input[k] for k in ('name', 'usages', 'designVersion', 'enabled', 'qsoCapacity')}
    update.update(version=design['version'], totalQuantity=0)
    check('总量不得低于实卡占用', admin.raw('PUT', design_path, update)[0] == 409)
    first = action(first, 'release')
    stock(0, 3)
    second = create(qsos[1:2])
    second = action(second, 'complete', {'method': 'HANDWRITTEN'})
    second = action(second, 'void', {'reason': '验证作废仍然耗用空白卡'})
    stock(1, 2)
    replacement = create(qsos[1:2])
    stock(2, 1)
    combined = create(qsos[2:4])
    check('多QSO实体卡只占一张', len(combined['qsoSnapshots']) == 2)
    stock(3, 0)
    check('无额度拒绝普通建卡', admin.raw('POST', scope + '/cards', command(qsos[4:]))[0] == 409)
    check('库存批次入口已移除', admin.raw('GET', scope + '/cardbatches')[0] == 404)
    check('禁止直接写业务存储', admin.raw('PUT', '/apis/qsl-management-v3.bi1kbu.com/v1alpha1/carddesigns/'
                                             + design['cardDesignId'], {})[0] == 403)
    other = admin.call('POST', API + '/instances',
                       {'requestId': key(), 'callsign': 'BI2TST'}, expected=(201,))
    check('按实例隔离卡款', admin.raw('GET', API + '/instances/' + other['callsignId']
                                   + '/carddesigns/' + design['cardDesignId'])[0] == 404)
    fixture = {'callsignId': instance['callsignId'], 'cardDesignId': design['cardDesignId'],
               'cards': [first['cardId'], second['cardId'], replacement['cardId'], combined['cardId']]}
    write(PRIVATE / 'stock-http-fixture.json', fixture)
    write(PRIVATE / 'stock-http-results.json', {'at': datetime.now(timezone.utc).isoformat(),
          'base': environment['base'], 'passed': True, 'checks': checks, 'fixture': fixture})
    print('PASS ordinary stock HTTP:', len(checks), 'checks; results in .dev/fut08/stock-http-results.json')


def readback():
    target()
    admin = Client(read(CREDENTIALS)['admin'])
    fixture = read(PRIVATE / 'stock-http-fixture.json')
    scope = API + '/instances/' + fixture['callsignId']
    result = admin.call('GET', scope + '/stock-summary?cardDesignId=' + fixture['cardDesignId'])['items'][0]
    assert (result['totalQuantity'], result['occupied'], result['reserved'], result['available']) == (3, 3, 0, 0)
    for card_id in fixture['cards']:
        value = admin.call('GET', scope + '/cards/' + card_id)
        assert 'batchId' not in value and value['cardDesignId'] == fixture['cardDesignId']
    write(PRIVATE / 'stock-http-readback.json', {'at': datetime.now(timezone.utc).isoformat(),
          'passed': True, 'cards': len(fixture['cards']), 'stock': result})
    print('PASS persisted stock and', len(fixture['cards']), 'card snapshots')


if __name__ == '__main__':
    if len(sys.argv) != 2 or sys.argv[1] not in ('verify', 'readback'):
        raise SystemExit('usage: fut08_stock_http.py verify|readback')
    (verify if sys.argv[1] == 'verify' else readback)()
