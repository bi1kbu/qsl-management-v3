"""Extend the guarded M7-03 source fixture with one dispatched parcel and an ADI import.

All API results and receipt capabilities remain under .dev/m7-03. Upload has no
idempotency key; an interrupted upload with unknown outcome requires inspection.
"""
import argparse
import hashlib
import json
import time
from urllib.parse import urlencode, urlsplit

import m7_03_backup_verify as base
from m3_02_smoke import multipart

EXTRA = base.PRIVATE / 'extra.json'
SNAPSHOT = base.PRIVATE / 'extra-snapshot.json'


def adi(count):
    records = []
    for n in range(count):
        fields = {'STATION_CALLSIGN': 'BI1M703', 'CALL': 'JA1IMPORT', 'QSO_DATE': '20261101',
                  'TIME_ON': f'{n // 3600:02d}{(n // 60) % 60:02d}{n % 60:02d}', 'MODE': 'SSB', 'BAND': '20m'}
        records.append(''.join(f'<{key}:{len(value)}>{value}' for key, value in fields.items()) + '<EOR>')
    return ('M703 fixture\n<ADIF_VER:5>3.1.6<EOH>' + ''.join(records)).encode('ascii')


def seed(client, count):
    fixture = base.env.read(base.FIXTURE)
    assert fixture['complete']
    if EXTRA.exists():
        state = base.env.read(EXTRA)
        assert state['count'] == count, 'resume with original count'
        assert not state['complete'], 'extra fixture already complete'
    else:
        state = {'count': count, 'complete': False, 'steps': {}, 'paths': {}}
        base.persist(EXTRA, state, exclusive=True)

    def save():
        base.persist(EXTRA, state)

    def command(name, path, body, expected=(200, 201)):
        if name not in state['steps']:
            state['steps'][name] = {'id': base.key(), 'path': path, 'body': body}
            save()
        step = state['steps'][name]
        assert step['path'] == path and step['body'] == body
        if 'result' not in step:
            step['result'] = client.call('POST', path, {'requestId': step['id'], **body}, expected=expected)
            save()
        return step['result']

    def transition(name, path, body, read_path, completed):
        if name not in state['steps']:
            state['steps'][name] = {'body': body, 'path': path}
            save()
        step = state['steps'][name]
        assert step['body'] == body and step['path'] == path
        if 'result' not in step:
            current = client.call('GET', read_path)
            if completed(current):
                step['result'] = current
            else:
                step['result'] = client.call('POST', path, body)
            save()
        return step['result']

    card_path = fixture['paths']['cards']
    if 'make-card' not in state['steps']:
        current = client.call('GET', card_path)
        assert current['stage'] == 'CREATION', 'card changed before extra fixture began'
        state['steps']['make-card'] = {'path': card_path + '/complete',
            'body': {'version': current['version'], 'method': 'HANDWRITTEN'}}
        save()
    make_body = state['steps']['make-card']['body']
    made = transition('make-card', card_path + '/complete', make_body, card_path,
        lambda card: card['stage'] == 'MADE' and card['production']['method'] == 'HANDWRITTEN')
    scope = base.env.API + '/instances/' + fixture['callsignId']
    parcel = command('parcel', scope + '/parcels', {'route': 'DIRECT', 'bureauId': None,
        'bureauVersion': None, 'recipient': 'M703收件人',
        'addressLine1': '北京市海淀区', 'addressLine2': 'M703验收地址',
        'postalCode': None, 'country': None, 'phone': None,
        'groups': [{'callsignId': fixture['callsignId'], 'recipientCallsign': 'JA1M703', 'email': None,
                    'cards': [{'cardId': made['cardId'], 'cardVersion': made['version']}]}]}, (201,))
    parcel_path = scope + '/parcels/' + parcel['parcelId']
    dispatched = transition('dispatch', parcel_path + '/dispatch',
        {'version': parcel['version'], 'method': 'POST', 'trackingNumber': None}, parcel_path,
        lambda value: value['dispatch'] is not None and value['dispatch']['method'] == 'POST')
    group = dispatched['groups'][0]
    if 'receiptLink' not in state:
        state['receiptLink'] = client.call('GET', parcel_path + '/receipt-link?' + urlencode({'groupId': group['groupId']}))
        save()
    state['paths']['parcel'] = parcel_path
    state['paths']['delivery'] = card_path + '/delivery'
    save()

    raw = adi(count)
    if 'import' not in state:
        assert not state.get('uploadStarted'), 'import upload result unknown; inspect source before resuming'
        state['uploadStarted'] = True
        save()
        body, content_type = multipart(raw, 'm703-fixture.adi', 'ADI')
        state['import'] = client.call('POST', scope + '/imports', body, expected=(200, 201), media=content_type)
        save()
    batch = state['import']
    import_path = scope + '/imports/' + batch['id']
    confirm = {'version': batch['version'], 'format': 'ADI', 'activityId': None,
               'sourceLabel': 'M703恢复验收', 'acknowledgeMissingIdentity': True}
    transition('confirm-import', import_path + '/confirm', confirm, import_path,
               lambda value: value['state'] in ('PREPARING', 'RUNNING', 'PAUSED', 'COMPLETED'))
    deadline = time.monotonic() + 300
    while True:
        current = client.call('GET', import_path)
        if current['state'] == 'COMPLETED':
            break
        if current['state'] == 'PAUSED':
            raise RuntimeError('import paused; inspect private fixture and task')
        if time.monotonic() >= deadline:
            raise TimeoutError('import still running; retry extra-seed later')
        time.sleep(0.5)
    original = client.call('GET', import_path + '/original')
    path = urlsplit(original['permalink']).path
    assert base.digest_file(client, path) == hashlib.sha256(raw).hexdigest()
    state['file'] = {'path': path, 'sha256': hashlib.sha256(raw).hexdigest()}
    state['paths']['import'] = import_path
    state['paths']['entries'] = import_path + '/entries?page=1&size=100'
    state['paths']['original'] = import_path + '/original'
    state['complete'] = True
    save()
    print(json.dumps({'operation': 'extra-seed', 'resources': len(state['paths']), 'records': count, 'files': 1}))


def collect(client, state):
    values = {name: base.normalized(client.call('GET', path)) for name, path in state['paths'].items()}
    assert values['import']['state'] == 'COMPLETED'
    assert values['entries']['total'] == state['count']
    return {'values': values, 'fileSha256': base.digest_file(client, state['file']['path'])}


def snapshot(client):
    state = base.env.read(EXTRA)
    assert state['complete'] and not SNAPSHOT.exists()
    values = collect(client, state)
    assert values['fileSha256'] == state['file']['sha256']
    values['fixtureSha256'] = hashlib.sha256(EXTRA.read_bytes()).hexdigest()
    base.persist(SNAPSHOT, values, exclusive=True)
    print(json.dumps({'operation': 'extra-snapshot', 'resources': len(values['values']),
                      'sha256': hashlib.sha256(SNAPSHOT.read_bytes()).hexdigest()}))


def verify(client):
    state, expected = base.env.read(EXTRA), base.env.read(SNAPSHOT)
    assert expected['fixtureSha256'] == hashlib.sha256(EXTRA.read_bytes()).hexdigest()
    actual = collect(client, state)
    assert actual['values'] == expected['values'], 'parcel or import differs'
    assert actual['fileSha256'] == expected['fileSha256'], 'import original differs'
    print(json.dumps({'operation': 'extra-verify', 'resources': len(actual['values']),
                      'sha256': hashlib.sha256(SNAPSHOT.read_bytes()).hexdigest()}))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=['extra-seed', 'extra-snapshot', 'extra-verify'])
    parser.add_argument('--profile', required=True, choices=['source', 'target', 'h2'])
    parser.add_argument('--count', type=int, default=2, choices=range(2, 1001), metavar='2..1000')
    args = parser.parse_args()
    if (args.mode != 'extra-verify') != (args.profile == 'source'):
        parser.error('extra-seed/extra-snapshot require source; extra-verify requires target or h2')
    client = base.client_for(args.profile)
    if args.mode == 'extra-seed':
        seed(client, args.count)
    elif args.mode == 'extra-snapshot':
        snapshot(client)
    else:
        verify(client)


if __name__ == '__main__':
    main()
