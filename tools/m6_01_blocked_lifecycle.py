"""Isolated blocked-instance continuation through return, hiding and release.

Prepare before deployment; run only after root confirms the final 8091 package.
The original verified3 and recipient snapshots are never written.
"""

import argparse
import sys

from m0_smoke import API, CONSOLE
from m6_01_smoke import Fixture, action, command, create_parcel, grant, group, return_card, token


def stock(f, occupied, qsl, online):
    value = f.call('GET', f.path('cardbatches', f.saved['batch']['batchId']), admin=True,
                   label='read the same original batch while its instance is blocked')
    f.check((value['occupied'], value['qslOccupied'], value['onlineEyeballOccupied'], value['available'])
            == (occupied, qsl, online, 10 - occupied) and not value['anomaly'],
            'only legal physical Card release changes the original batch derived stock')


def run(f, version):
    f.step = 'new small fixture with original authorized operator and two creation-stage Cards'
    plugin = f.call('GET', '/apis/plugin.halo.run/v1alpha1/plugins/qsl-management', admin=True,
                    label='read the final ordinary package for blocked lifecycle verification')
    f.check(plugin['spec']['version'] == version and plugin['status']['phase'] == 'STARTED',
            'the explicitly requested final package is running')
    f.saved['pluginVersion'] = version
    f.call('POST', CONSOLE + '/users', {**f.operator, 'displayName': f.operator['name'],
           'email': f.operator['name'] + '@example.invalid', 'roles': ['qsl-management-operator']},
           (200, 201), 'provision only this lifecycle fixture operator', admin=True)
    instance = f.call('POST', API + '/instances', {'requestId': token(), 'callsign': 'BI1M601'},
                      (201,), 'create a distinct lifecycle-only BI1M601 instance')
    f.saved['scopes'].append(instance['callsignId'])
    f.saved['instances'].append(instance)
    f.save()
    grant(f, 'OPERATE')
    f.saved['targets'].append(f.path('grants'))
    f.saved['design'] = f.create('carddesigns', name='M601封锁续办兼用卡款', purpose='BOTH', qsoCapacity=1,
                                 enabled=True, designVersion='1')
    f.saved['batch'] = f.create('cardbatches', cardDesignId=f.saved['design']['cardDesignId'],
                                name='M601封锁续办批次', totalQuantity=10, initialAvailable=10, enabled=True)
    source = f.create('qsos', activityId=instance['defaultActivity']['activityId'], qsoDate='2026-10-28',
                       timeOn='16:01', stationCallsign='BI1M601/P', call='JA1M621/P', mode='SSB', band='20m',
                       myCity='M601封锁前我方原文', qth='M601封锁前对方原文')
    qsl = f.create('cards', batchId=f.saved['batch']['batchId'], qsoIds=[source['qsoId']])
    exchange = f.create('eyeball-exchanges', source='M601封锁前独立线上登记', fields={
        'stationCallsign': 'BI1M601/P', 'call': 'JA1M621/P', 'exchangeDate': '2026-10-28',
        'exchangeTime': '16:02', 'location': 'M601原线上地点', 'message': 'M601原线上留言'})
    eye = f.remember('cards', f.call('POST', f.path('eyeball-cards'), {'requestId': token(),
        'batchId': f.saved['batch']['batchId'], 'exchangeId': exchange['id'], 'exchangeVersion': exchange['version'],
        'designVersion': f.saved['design']['version'], 'batchVersion': f.saved['batch']['version']},
        (201,), 'create the second original physical Card before blocking'))
    stock(f, 2, 1, 1)

    f.step = 'blocking preserves current continuation rights while refusing new Cards'
    gov = API + '/instance-governance/' + instance['callsignId']
    state = f.call('GET', gov, admin=True, label='read only the new lifecycle instance governance')
    f.call('PUT', gov + '/block', {'version': state['version'], 'blocked': True}, admin=True,
           label='block the new lifecycle instance before every continuation action')
    context = f.call('GET', API + '/card-instances/' + instance['callsignId'], user=f.operator,
                     label='read current Card continuation context under the original operator grant')
    f.check(context['permissions']['canContinueCards'] and not context['permissions']['canManageExistingCards'],
            'blocking retains operation rights without granting management rights')
    f.call('POST', f.path('cards'), {'requestId': token(), 'batchId': f.saved['batch']['batchId'],
           'qsoIds': [source['qsoId']]}, (403,), 'blocking still refuses a new Card under the original operator', user=f.operator)

    f.step = 'original operator corrects only non-callsign content and completes both existing Cards while blocked'
    fields = {key: value for key, value in qsl['qsoSnapshots'][0].items()
              if key not in ('qsoId', 'activityId', 'activityName')}
    qsl = f.call('PUT', f.path('cards', qsl['cardId']) + '/qsos/' + source['qsoId'],
                 {**fields, 'version': qsl['version'], 'qth': 'M601封锁后仅更正卡面位置', 'confirmIncomplete': True},
                 user=f.operator, label='correct existing QSL non-callsign snapshot content while blocked')
    eye = f.call('PUT', f.path('cards', eye['cardId']) + '/eyeball',
                 {'version': eye['version'], 'fields': {**exchange['fields'], 'message': 'M601封锁后仅更正卡面留言'},
                  'occasion': None}, user=f.operator,
                 label='correct existing online eye non-callsign content while blocked')
    f.check(qsl['qsoSnapshots'][0]['call'] == source['call']
            and qsl['qsoSnapshots'][0]['qth'] != source['qth']
            and eye['eyeball']['fields']['call'] == exchange['fields']['call']
            and eye['eyeball']['fields']['message'] != exchange['fields']['message'],
            'both Card corrections preserve the complete recipient call and independent original source facts')
    qsl, eye = action(f, qsl, 'complete', f.operator), action(f, eye, 'complete', f.operator)
    parcel = create_parcel(f, command([group(f, 0, 'JA1M621', [qsl, eye])]), user=f.operator)
    f.check(set(parcel['groups'][0]['cardIds']) == {qsl['cardId'], eye['cardId']},
            'the original operator packs both made existing Cards while blocked')
    f.call('POST', f.path('cards', qsl['cardId']) + '/release', {'version': qsl['version']}, (409,),
           'blocking continuation never bypasses the packed Card release prerequisite', user=f.operator)
    stock(f, 2, 1, 1)

    f.step = 'blocked-instance original operator returns both physical Cards then returns each to creation'
    for card in (qsl, eye):
        parcel = return_card(f, parcel, card, user=f.operator)
        returned = f.get('cards', card['cardId'], user=f.operator)
        f.check(returned['stage'] == 'REWORK' and len(returned['returnHistory']) == 1
                and returned['returnHistory'][0]['parcelId'] == parcel['parcelId'],
                'blocked parcel return records the original package history and requires remaking the same physical Card')
        created = action(f, returned, 'return-to-creation', f.operator)
        f.check(created['stage'] == 'CREATION' and not created['released'] and len(created['returnHistory']) == 2,
                'blocked original operator can complete the second return step without allocating or releasing stock')
        if card['type'] == 'QSL':
            qsl = created
        else:
            eye = created
    f.check(all(not row['active'] and row['cardIds'] == [] for row in parcel['groups']),
            'the emptied physical parcel preserves only its inactive historical group')
    stock(f, 2, 1, 1)

    f.step = 'soft deletion retains stock and source links; controlled read and legal release retain existing permissions'
    f.call('POST', f.path('cards', qsl['cardId']) + '/soft-delete', {'version': qsl['version']}, (403,),
           'operation-only grant cannot soft-delete even an old blocked Card', user=f.operator)
    hidden = action(f, qsl, 'soft-delete')
    f.check(hidden['deleted'] and not hidden['released'] and hidden['currentQsoIds'] == [source['qsoId']],
            'authorized blocked soft deletion keeps the original QSO association and physical occupancy')
    f.compare(f.get('cards', qsl['cardId'], user=f.operator), hidden,
              'existing P03 operation grant retains full hidden Card read while blocked')
    f.compare(f.get('cards', qsl['cardId']), hidden, 'original owner retains controlled full read of the hidden blocked Card')
    stock(f, 2, 1, 1)
    released_qsl = action(f, hidden, 'release')
    stock(f, 1, 0, 1)
    released_eye = action(f, eye, 'release', f.operator)
    stock(f, 0, 0, 0)
    f.check(released_qsl['released'] and released_qsl['deleted'] and released_qsl['currentQsoIds'] == []
            and released_qsl['qsoSnapshots'] == hidden['qsoSnapshots']
            and released_qsl['returnHistory'] == hidden['returnHistory']
            and released_eye['released'] and released_eye['currentExchangeId'] is None
            and released_eye['eyeball'] == eye['eyeball'] and released_eye['returnHistory'] == eye['returnHistory'],
            'legal releases restore only the two original batch units and retain all snapshots and return history')
    f.compare(f.call('GET', f.path('qsos', source['qsoId']), admin=True,
                     label='authorized superuser reads original QSO while its instance is blocked'), source,
              'the blocked full Card lifecycle never changes original QSO facts or version')
    f.compare(f.call('GET', f.path('eyeball-exchanges', exchange['id']), admin=True,
                     label='authorized superuser reads original exchange while its instance is blocked'), exchange,
              'the blocked full Card lifecycle never changes original exchange facts or version')
    f.check(f.call('GET', gov, admin=True, label='verify governance remained blocked through both releases')['blocked'],
            'every correction, completion, packing, return, hiding and release occurred before unblocking')

    f.step = 'finish isolated fixture governance then freeze all final business facts and audit history'
    state = f.call('GET', gov, admin=True, label='read final isolated governance version')
    f.call('PUT', gov + '/block', {'version': state['version'], 'blocked': False}, admin=True,
           label='unblock only after the complete blocked lifecycle for normal immutable source readback')
    f.saved['verificationCase'] = 'Both existing QSL and online eye Cards: blocked correction, completion, packing, return to production/creation, controlled hiding and legal release'
    f.freeze()


def main():
    sys.stdout.reconfigure(encoding='utf-8')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--run', required=True)
    parser.add_argument('--expected-version', required=True)
    args = parser.parse_args()
    fixture = Fixture('smoke', 'blocked-' + args.run)
    try:
        run(fixture, args.expected_version)
        passed = all(row['passed'] for row in fixture.checks)
    except Exception as error:
        fixture.finish(False, error)
        raise SystemExit(1)
    fixture.finish(passed)
    raise SystemExit(0 if passed else 1)


if __name__ == '__main__':
    main()
