"""Small first-packing recipient check on a new isolated M601 scope.

Usage: python tools/m6_01_recipient.py --run verified --expected-version <version>
The existing verified3 fixture is never changed. Simple complete calls and one
known suffix have a fixed derived main; complex calls use an explicit manual
main. Create and add-cards both exercise the same service boundary.
"""

import argparse
import sys

from m0_smoke import API
from m6_01_smoke import Fixture, action, add, command, create_parcel, group, token


def qsl(f, full_call, minute, subject=None):
    source = f.create('qsos', activityId=f.saved['instances'][0]['defaultActivity']['activityId'],
                      qsoDate='2026-10-28', timeOn=f'14:{minute:02d}', stationCallsign='BI1M601/P',
                      call=full_call, callSubject=subject, mode='SSB', band='20m', myCity='M601主号专项', qth='原始对方位置')
    card = f.create('cards', batchId=f.saved['batch']['batchId'], qsoIds=[source['qsoId']])
    return source, action(f, card, 'complete')


def eye(f, full_call, minute):
    source = f.create('eyeball-exchanges', source='M601主号专项', fields={'stationCallsign': 'BI1M601/P',
        'call': full_call, 'exchangeDate': '2026-10-28', 'exchangeTime': f'15:{minute:02d}', 'location': None, 'message': None})
    card = f.call('POST', f.path('eyeball-cards'), {'requestId': token(), 'batchId': f.saved['batch']['batchId'],
        'exchangeId': source['id'], 'exchangeVersion': source['version'], 'designVersion': f.saved['design']['version'],
        'batchVersion': f.saved['batch']['version']}, (201,), 'create online eye recipient specimen')
    return source, action(f, f.remember('cards', card), 'complete')


def run(f, version):
    f.step = 'fresh small recipient fixture and explicit original source facts'
    plugin = f.call('GET', '/apis/plugin.halo.run/v1alpha1/plugins/qsl-management', admin=True,
                    label='read deployed final recipient-rule package')
    f.check(plugin['spec']['version'] == version and plugin['status']['phase'] == 'STARTED',
            'the requested recipient-rule package has started')
    f.saved['pluginVersion'] = version
    instance = f.call('POST', API + '/instances', {'requestId': token(), 'callsign': 'BI1M601'},
                      (201,), 'create a separate recipient-rule instance')
    f.saved['scopes'].append(instance['callsignId'])
    f.saved['instances'].append(instance)
    f.save()
    f.saved['design'] = f.create('carddesigns', name='M601主号专项兼用卡款', purpose='BOTH', qsoCapacity=1,
                                 enabled=True, designVersion='1')
    f.saved['batch'] = f.create('cardbatches', cardDesignId=f.saved['design']['cardDesignId'], name='M601主号专项批次',
                                totalQuantity=10, initialAvailable=10, enabled=True)
    suffix_source, suffix = qsl(f, 'JA1M611/P', 1)
    plain_source, plain = qsl(f, 'JA1M612', 2)
    simple_eye_source, simple_eye = eye(f, 'JA1M613/M', 1)
    complex_source, complex_qsl = qsl(f, 'JA1/BI1M601/P', 3, 'BI1M601')
    complex_eye_source, complex_eye = eye(f, 'DL/JA1M614/QRP', 2)
    sources = [('qsos', value['qsoId'], value) for value in (suffix_source, plain_source, complex_source)]
    sources.extend(('eyeball-exchanges', value['id'], value) for value in (simple_eye_source, complex_eye_source))

    f.step = 'simple calls have a fixed main on first create and first append'
    for invalid in ('JA1WRONG',):
        create_parcel(f, command([group(f, 0, invalid, [suffix])]), statuses=(409,))
    for invalid in ('JA1M611/P', 'JA1 M611'):
        create_parcel(f, command([group(f, 0, invalid, [suffix])]), statuses=(400,))
    parcel = create_parcel(f, command([group(f, 0, ' ja1m611 ', [suffix])]))
    f.check(parcel['groups'][0]['recipientCallsign'] == 'JA1M611',
            'single known suffix is removed only to the fixed normalized confirmed main')
    add(f, parcel, [group(f, 0, 'JA1WRONG', [plain])], statuses=(409,))
    parcel = add(f, parcel, [group(f, 0, 'JA1M612', [plain])])
    add(f, parcel, [group(f, 0, 'JA1WRONG', [simple_eye])], statuses=(409,))
    parcel = add(f, parcel, [group(f, 0, 'JA1M613', [simple_eye])])
    f.check({row['recipientCallsign'] for row in parcel['groups'] if row['active']} == {'JA1M611', 'JA1M612', 'JA1M613'},
            'plain QSL and one-suffix online eye cards retain their own fixed main when first appended')

    f.step = 'complex prefixes and multiple parts require an explicit manual selection'
    manual = create_parcel(f, command([group(f, 0, 'K1MANUAL', [complex_qsl])]))
    manual = add(f, manual, [group(f, 0, 'K2MANUAL', [complex_eye])])
    f.check({row['recipientCallsign'] for row in manual['groups'] if row['active']} == {'K1MANUAL', 'K2MANUAL'},
            'complex complete QSL and online eye calls accept the explicit manually confirmed well-formed mains')
    for resource, object_id, before in sources:
        f.compare(f.get(resource, object_id), before, 'recipient selection never rewrites the original complete source callsign or version')
    for card in (suffix, plain, simple_eye, complex_qsl, complex_eye):
        f.compare(f.get('cards', card['cardId']), card, 'first packing and append preserve the independently made Card and its complete callsign')
    stock = f.get('cardbatches', f.saved['batch']['batchId'])
    f.check((stock['occupied'], stock['qslOccupied'], stock['onlineEyeballOccupied'], stock['available']) == (5, 3, 2, 5),
            'all recipient refusals, first packing and appends leave exactly five original physical Card units')
    f.saved['verificationCase'] = 'First packing: fixed derived simple main; explicit manual main for complex calls'
    f.freeze()


def main():
    sys.stdout.reconfigure(encoding='utf-8')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--run', required=True)
    parser.add_argument('--expected-version', required=True)
    args = parser.parse_args()
    fixture = Fixture('smoke', 'recipient-' + args.run)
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
