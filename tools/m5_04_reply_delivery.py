"""Verify a fresh direct received-source online eye reply through postal receipt.

Usage: python tools/m5_04_reply_delivery.py --run verified --expected-version 3.0.0-m5.4.1
Creates only a new isolated BI1M504 fixture. Public receipt tokens and complete
responses stay in ignored .dev. It never mutates the verified4 restart fixture.
This incremental delivery is performed after the ordinary package restart; it
does not claim another process restart after the newly created parcel.
"""

import argparse
from contextlib import redirect_stdout
import io
import json
import sys

from m0_smoke import request
from m5_04_smoke import create, get, token
from m5_04_support import Fixture


PUBLIC = '/apis/api.qsl.halo.run/v1alpha1/receipt'


def public_call(f, action, body, statuses=(200,), label='public receipt read'):
    assert action in ('view', 'confirm')
    expected = f.saved['publicBody']
    assert body == expected or (action == 'confirm' and body == {**expected, 'acknowledgement': 'ALL_RECEIVED'})
    with redirect_stdout(io.StringIO()):
        status, value = request('POST', PUBLIC + '/' + action, body)
    f.trace.append({'method': 'POST', 'path': PUBLIC + '/' + action, 'status': status,
                    'request': body, 'response': value, 'label': label})
    f.check(status in statuses, label + ' returns expected HTTP status')
    return value


def public_summary(f, value, card, received, reason):
    f.check(set(value) == {'senderCallsign', 'recipientCallsign', 'cards', 'confirmedAt'}
            and len(value['cards']) == 1,
            'public receipt contains only the established sender, recipient, Card summary and confirmation time')
    item = value['cards'][0]
    f.check(set(item) == {'cardId', 'qsos', 'type', 'exchangeDate', 'exchangeTime'}
            and item['cardId'] == card['cardId'] and item['type'] == 'EYEBALL_ONLINE' and item['qsos'] == []
            and item['exchangeDate'] == card['eyeball']['fields']['exchangeDate']
            and item['exchangeTime'] == card['eyeball']['fields']['exchangeTime'],
            'direct-source public eye summary preserves actual UTC exchange facts without invented QSO')
    serialized = json.dumps(value, ensure_ascii=False)
    private_values = [received['id'], received['fields']['note'], reason,
                      card['eyeball']['fields']['location'], card['eyeball']['fields']['message']]
    f.check(all(secret not in serialized for secret in private_values)
            and all(key not in serialized for key in ('receivedItemId', 'receivedReply', 'receivedLinks', 'reason')),
            'anonymous public content reveals no received source, received ID, reason, private note or face message')


def run(f, expected_version):
    f.step = 'fresh direct-source online eye fixture on the ordinary package'
    plugin = f.call('GET', '/apis/plugin.halo.run/v1alpha1/plugins/qsl-management', user=f.admin,
                    label='read ordinary package version before incremental delivery')
    f.check(plugin['spec']['version'] == expected_version and plugin['status']['phase'] == 'STARTED',
            'the expected final ordinary package is started')
    f.create_instance()
    design = create(f, 'carddesigns', name='M504 direct reply delivery', purpose='EYEBALL', qsoCapacity=1,
                    enabled=True, designVersion='1')
    batch = create(f, 'cardbatches', cardDesignId=design['cardDesignId'], name='M504 direct delivery stock',
                   totalQuantity=3, initialAvailable=3, enabled=True)
    received = create(f, 'received-items', fields={'kind': 'EYEBALL', 'call': 'BG4M504/P',
                      'receivedDate': '2026-10-28', 'name': None,
                      'note': 'M504-private-received-note-' + token()}, images=[])
    reason = 'M504-private-association-reason-' + token()
    command = {'requestId': token(), 'batchId': batch['batchId'], 'designVersion': design['version'],
               'batchVersion': batch['version'], 'receivedVersion': received['version'], 'kind': 'ONLINE',
               'fields': {'stationCallsign': 'BI1M504/P', 'call': 'BG4M504/P', 'exchangeDate': '2026-10-27',
                          'exchangeTime': '16:17:18', 'location': 'M504-private-location-' + token(),
                          'message': 'M504-private-face-message-' + token()}, 'occasion': None, 'reason': reason}
    card = f.call('POST', f.path('received-items', received['id']) + '/reply-eyeball', command, statuses=(201,),
                  label='create one direct-source online eye reply without exchange registration')
    f.remember('cards', card['cardId'])
    f.check(card['eyeball']['exchangeId'] is None and card['currentExchangeId'] is None
            and card['currentQsoIds'] == card['qsoSnapshots'] == [] and card['type'] == 'EYEBALL_ONLINE',
            'the new postal Card has a received source and no synthetic exchange or QSO')
    card = f.call('POST', f.path('cards', card['cardId']) + '/complete',
                  {'version': card['version'], 'method': 'HANDWRITTEN'},
                  label='complete direct-source online Card production')
    f.check(card['stage'] == 'MADE' and card['production']['method'] == 'HANDWRITTEN',
            'direct-source Card follows the normal production lifecycle')

    f.step = 'single-Card postal packing, dispatch and anonymous receipt'
    parcel = f.call('POST', f.path('parcels'), {'requestId': token(), 'cardId': card['cardId'],
                    'cardVersion': card['version'], 'recipientCallsign': 'BG4M504', 'recipient': 'M504 direct recipient',
                    'address': 'M504 direct postal address', 'country': None, 'postalCode': None, 'phone': None,
                    'email': None}, statuses=(201,), label='pack the direct-source online Card into one postal parcel')
    f.remember('parcels', parcel['parcelId'])
    target = f.path('parcels', parcel['parcelId'])
    parcel = f.call('POST', target + '/dispatch', {'version': parcel['version'], 'method': 'POST',
                    'trackingNumber': None}, label='record the actual postal dispatch')
    link = f.call('GET', target + '/receipt-link', label='owner reads the dedicated public receipt link privately')
    parcel_id, group_id, receipt_token = link['path'].split('#', 1)[1].split('/')
    f.check(parcel_id == parcel['parcelId'], 'public receipt capability belongs to the new isolated parcel')
    f.saved['publicBody'] = {'parcelId': parcel_id, 'groupId': group_id, 'token': receipt_token}
    f.save()
    before = public_call(f, 'view', f.saved['publicBody'], label='anonymous reads the direct-source online parcel')
    public_summary(f, before, card, received, reason)
    f.check(before['confirmedAt'] is None, 'parcel receipt remains unconfirmed until explicit recipient acknowledgement')
    acknowledgement = {**f.saved['publicBody'], 'acknowledgement': 'ALL_RECEIVED'}
    confirmed = public_call(f, 'confirm', acknowledgement, label='anonymous explicitly confirms the one-Card group')
    public_summary(f, confirmed, card, received, reason)
    f.check(confirmed['confirmedAt'] is not None
            and public_call(f, 'confirm', acknowledgement, label='repeat the same public acknowledgement') == confirmed,
            'direct-source postal receipt records one stable confirmation identity and time')
    f.check(public_call(f, 'view', f.saved['publicBody'], label='read the confirmed public receipt again') == confirmed,
            'confirmed public read preserves the same permitted summary')
    f.saved['publicConfirmed'] = confirmed
    f.save()

    f.step = 'independent source, private association and physical stock after receipt'
    f.check(get(f, 'cards', card['cardId']) == card and get(f, 'received-items', received['id']) == received,
            'postal packing, dispatch and receipt preserve complete source facts and independent Card content')
    history_target = f.path('cards', card['cardId']) + '/received-links'
    history = f.call('GET', history_target, label='owner reads original creation source and private association reason')
    f.check(history['source']['receivedItemId'] == received['id'] and len(history['items']) == 1
            and history['items'][0]['current'] and history['items'][0]['reason'] == reason,
            'the original received source and current private reason remain available only through authorized history')
    f.saved['targets'].append(history_target)
    inventory = get(f, 'cardbatches', batch['batchId'])
    f.check((inventory['occupied'], inventory['onlineEyeballOccupied'], inventory['qslOccupied'],
             inventory['offlineEyeballOccupied'], inventory['available'], inventory['anomaly']) == (1, 1, 0, 0, 2, False),
            'the entire postal flow occupies exactly one physical online eye Card')
    f.check(f.call('GET', f.path('eyeball-exchanges'), label='read exchange registrations after direct-source delivery')['total'] == 0
            and f.call('GET', f.path('qsos'), label='read QSO after direct-source delivery')['total'] == 0
            and f.call('GET', f.path('activities'), label='read activities after direct-source delivery')['total'] == 1,
            'direct-source postal delivery creates no exchange registration, QSO or extra activity')
    f.saved['verificationScope'] = 'Created after final ordinary-package restart; no additional restart after this new parcel'
    f.freeze()


def main():
    sys.stdout.reconfigure(encoding='utf-8')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--run', required=True)
    parser.add_argument('--expected-version', default='3.0.0-m5.4.1')
    args = parser.parse_args()
    fixture = Fixture('smoke', 'reply-delivery-' + args.run)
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
