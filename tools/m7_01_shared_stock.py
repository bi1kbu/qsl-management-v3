"""Current AC12 quantities, independent incoming objects and protected images."""

from hashlib import sha256
from urllib.parse import urlsplit

from m0_smoke import API, request
from m1_02_smoke import png_fixture, upload_fixture
from m5_05_smoke import action, connect, create_eye, eye_fields, offline, stock
from m6_05_lifecycle import wait_plugin
from m6_05_recovery import TARGET, key
from m7_01_parcel_flow import Fixture
from m7_01_platform import VERSION


def run(f):
    instance = f.call('POST', API + '/instances', {'requestId': key(), 'callsign': 'BI1M601'},
                      (201,), 'create isolated AC12 instance')
    f.saved['scopes'].append(instance['callsignId'])
    f.saved['instances'].append(instance)
    pictures = []
    for color in ((30, 90, 160), (160, 70, 35)):
        data = png_fixture(*color)
        image = upload_fixture(f.owner, data, 'image/png', 'png', base=TARGET)
        name = image['metadata']['name']
        f.saved['attachments'][name] = {'path': urlsplit(image['status']['permalink']).path, 'hash': sha256(data).hexdigest()}
        pictures.append(name)
    f.check(len(pictures) == 2, 'two personal local images uploaded with exact byte verification')
    f.saved['design'] = f.create('carddesigns', name='M701 AC12兼用卡款', purpose='BOTH', qsoCapacity=1,
                                 enabled=True, imageAttachmentName=pictures[0])
    f.saved['batch'] = f.create('cardbatches', cardDesignId=f.saved['design']['cardDesignId'],
                                name='200/180', totalQuantity=200, initialAvailable=180, enabled=True)
    stock(f, 0, 0, 0, 'AC12 total 200, initially available 180, no physical occupancy')
    qsos = [f.create('qsos', activityId=instance['defaultActivity']['activityId'], qsoDate='2026-11-01',
                    timeOn=f'10:{index:02d}', stationCallsign='BI1M701STOCK/P', call='BG4M505/P', mode='SSB',
                    band='20m', myCity='北京', qth='天津') for index in range(10)]
    online = f.create('eyeball-exchanges', source=None, fields=eye_fields('JA1M505'))
    local = f.create('eyeball-exchanges', source=None, fields=eye_fields('BG4M505/P'), kind='OFFLINE', offline=offline())
    received = [f.create('received-items', fields={'kind': kind, 'call': call, 'receivedDate': '2026-11-01',
                  'name': '独立纪念物' if kind == 'OTHER' else None, 'note': None},
                  images=[{'attachmentName': pictures[0], 'side': 'FRONT', 'purpose': '收到原图'}] if index == 1 else [])
                for index, (kind, call) in enumerate((('QSL', 'JA1RECV'), ('QSL', 'BG4M505/P'),
                                                      ('EYEBALL', 'BG4M505/P'), ('OTHER', None)))]
    f.check([row['number'] for row in received] == ['R-000001', 'R-000002', 'R-000003', 'R-000004'],
            'two QSL cards, one eye card and one souvenir have four independent fixed numbers')
    received[1] = f.call('PUT', f.path('received-items', received[1]['id']), {'version': received[1]['version'],
        'fields': received[1]['fields'], 'images': [{'attachmentName': pictures[1], 'side': 'BACK', 'purpose': '更正后图'}]},
        label='change received display image while preserving original reference')
    f.check(received[1]['imageHistory'][0]['reference']['attachmentName'] == pictures[0],
            'old received image reference remains in history')
    stock(f, 0, 0, 0, 'QSO, exchange registrations, received objects and images consume no blank cards')
    cards = [f.create('cards', batchId=f.saved['batch']['batchId'], qsoIds=[qso['qsoId']]) for qso in qsos]
    stock(f, 10, 0, 0, 'ten QSL physical cards leave 170 available')
    online_cards = [create_eye(f, online) for _ in range(5)]
    stock(f, 10, 5, 0, 'five online eye cards leave 165 available')
    local_cards = [create_eye(f, local) for _ in range(5)]
    stock(f, 10, 5, 5, 'ten QSL plus five online and five offline cards leave 160 available')
    f.check(all(card['batchId'] == f.saved['batch']['batchId'] for card in cards + online_cards + local_cards),
            'all twenty physical cards occupy the same original batch')
    cards[8] = connect(f, received[1], cards[8])
    cards[8] = connect(f, received[3], cards[8], '纪念物与本次回卡已人工核对')
    connect(f, received[2], local_cards[0])
    f.compare(f.get('eyeball-exchanges', local['id']), local,
              'received association does not rewrite historical giving declarations')
    for index in (8, 9):
        cards[index] = action(f, cards[index], 'soft-delete')
    stock(f, 10, 5, 5, 'hiding two unproduced cards does not release inventory')
    for index in (8, 9):
        cards[index] = action(f, cards[index], 'release')
    stock(f, 8, 5, 5, 'two legal unproduced QSL releases leave occupied 18 and available 162')
    action(f, cards[9], 'release')
    stock(f, 8, 5, 5, 'repeated release does not refund inventory twice')
    for item in (received[1], received[3]):
        links = f.call('GET', f.path('received-items', item['id']) + '/card-links')['items']
        f.check(len(links) == 1 and not links[0]['current'] and links[0]['released'],
                'legal release ends current received link and preserves its history')
        f.compare(f.get('received-items', item['id']), item, 'release preserves independently numbered incoming item')
    for qso in qsos:
        f.compare(f.get('qsos', qso['qsoId']), qso, 'cross-module operations preserve original QSO fields and version')
    for name in pictures:
        assert name in f.saved['attachments']
        status, _ = request('DELETE', '/apis/storage.halo.run/v1alpha1/attachments/' + name, user=f.admin, base=TARGET)
        f.check(status == 403, 'superuser cannot delete a currently or historically referenced image')
    f.images()
    f.save()


if __name__ == '__main__':
    wait_plugin(True, VERSION)
    fixture = Fixture(label='shared-stock')
    try:
        run(fixture)
    except Exception as error:
        fixture.finish(False, error)
        raise
    fixture.finish(True)
