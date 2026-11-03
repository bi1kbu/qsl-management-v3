"""M7-03 small business fixture and read-only comparison on the guarded 8094 profiles.

Run seed/snapshot only on source, and verify on target or h2 after restore.
Full responses and identifiers stay in .dev/m7-03; stdout contains counts/hashes only.
"""
import argparse
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import uuid
from urllib.parse import urlsplit

import m7_03_env as env
import m7_03_restore_env as profiles
from m1_02_smoke import png_fixture

PRIVATE = profiles.SOURCE / 'backup-verification'
FIXTURE = PRIVATE / 'fixture.json'
SNAPSHOT = PRIVATE / 'snapshot.json'
ATTACHMENTS = '/apis/uc.api.storage.halo.run/v1alpha1/attachments/-/upload'


def key():
    return str(uuid.uuid4())


def persist(path, value, exclusive=False):
    path.parent.mkdir(parents=True, exist_ok=True)
    text = json.dumps(value, ensure_ascii=False, indent=2) + '\n'
    with path.open('x' if exclusive else 'w', encoding='utf-8', newline='\n') as out:
        out.write(text)


def client_for(profile):
    directory = profiles.profile(profile)
    profiles.configure(directory)
    profiles.validate_profile(directory, True)
    assert env.BASE == 'http://127.0.0.1:8094'
    return env.Client(env.read(directory / 'credentials.json')['admin'])


def upload(client, raw):
    boundary = 'm703-' + uuid.uuid4().hex
    body = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="fixture.png"\r\n'
            'Content-Type: image/png\r\n\r\n').encode('ascii') + raw + f'\r\n--{boundary}--\r\n'.encode('ascii')
    return client.call('POST', ATTACHMENTS, body, media='multipart/form-data; boundary=' + boundary)


def digest_file(client, path):
    assert path.startswith('/upload/') and not path.startswith('//')
    from urllib.request import Request
    with client.opener.open(Request(env.BASE + path), timeout=30) as response:
        assert response.status == 200
        h = hashlib.sha256()
        while chunk := response.read(65536):
            h.update(chunk)
        return h.hexdigest()


def seed(client):
    if FIXTURE.exists():
        fixture = env.read(FIXTURE)
        assert not fixture['complete'], 'fixture already completed'
    else:
        fixture = {'createdAt': datetime.now(timezone.utc).isoformat(), 'complete': False,
                   'paths': {}, 'files': {}, 'steps': {}}
        persist(FIXTURE, fixture, exclusive=True)

    def save():
        persist(FIXTURE, fixture)

    def remember(name, path):
        fixture['paths'][name] = path
        save()

    def command(name, path, body, expected=(200, 201)):
        steps = fixture['steps']
        if name not in steps:
            steps[name] = {'requestId': key(), 'path': path, 'body': body}
            save()
        step = steps[name]
        assert step['path'] == path and step['body'] == body, 'fixture command changed'
        if 'result' not in step:
            step['result'] = client.call('POST', path, {'requestId': step['requestId'], **body}, expected=expected)
            save()
        return step['result']

    instance = command('instance', env.API + '/instances', {'callsign': 'BI1M703'}, (201,))
    scope = env.API + '/instances/' + instance['callsignId']
    fixture['callsignId'] = instance['callsignId']
    fixture['activityId'] = instance['defaultActivity']['activityId']
    remember('instance', scope)
    remember('activity', scope + '/activities/' + fixture['activityId'])
    raw = png_fixture(40, 100, 180)
    if 'image' not in fixture['files']:
        # Native attachment upload has no request ID. A lost response cannot be retried safely.
        assert not fixture.get('uploadStarted'), 'upload result unknown; inspect native attachments before retry'
        fixture['uploadStarted'] = True
        save()
        image = upload(client, raw)
        path = urlsplit(image['status']['permalink']).path
        fixture['files']['image'] = {'name': image['metadata']['name'], 'path': path,
                                     'sha256': hashlib.sha256(raw).hexdigest()}
        save()
    image = fixture['files']['image']
    assert digest_file(client, image['path']) == image['sha256']
    name = image['name']

    def create(resource, body, id_field):
        value = command(resource, scope + '/' + resource, body)
        remember(resource, scope + '/' + resource + '/' + value[id_field])
        return value

    qso = create('qsos', {'activityId': fixture['activityId'], 'qsoDate': '2026-11-01', 'timeOn': '01:23:45',
        'stationCallsign': 'BI1M703', 'call': 'JA1M703', 'mode': 'SSB', 'band': '20m',
        'myCity': '北京', 'qth': '东京', 'details': {'comment': '备份恢复中文原文'}}, 'qsoId')
    design = create('carddesigns', {'name': 'M703图片卡款', 'purpose': 'QSL', 'qsoCapacity': 1,
        'enabled': True, 'imageAttachmentName': name}, 'cardDesignId')
    batch = create('cardbatches', {'cardDesignId': design['cardDesignId'], 'name': 'M703批次',
        'totalQuantity': 10, 'initialAvailable': 10}, 'batchId')
    card = create('cards', {'batchId': batch['batchId'], 'qsoIds': [qso['qsoId']]}, 'cardId')
    received = create('received-items', {'fields': {'kind': 'QSL', 'call': 'JA1M703',
        'receivedDate': '2026-11-01', 'name': None, 'note': '实物中文原文'},
        'images': [{'attachmentName': name, 'side': 'FRONT', 'purpose': '正面'}]}, 'id')
    command('received-link', fixture['paths']['received-items'] + '/card-links', {
        'cardId': card['cardId'], 'cardVersion': card['version'], 'receivedVersion': received['version'],
        'reason': None})
    remember('received-links', fixture['paths']['received-items'] + '/card-links')
    remember('stock', scope + '/stock-summary?cardDesignId=' + design['cardDesignId'])
    fixture['complete'] = True
    save()
    print(json.dumps({'operation': 'seed', 'resources': len(fixture['paths']), 'files': len(fixture['files'])}))


# Compare business values, excluding versions and mutable identity/permission display metadata.
FIELDS = {
    'instance': ('callsignId', 'callsign', 'defaultActivity'),
    'activity': ('id', 'callsignId', 'name', 'defaultActivity', 'deleted'),
    'qsos': ('qsoId', 'activityId', 'qsoDate', 'timeOn', 'stationCallsign', 'call', 'mode', 'band', 'myCity', 'qth', 'details'),
    'carddesigns': ('cardDesignId', 'name', 'purpose', 'qsoCapacity', 'image'),
    'cardbatches': ('batchId', 'cardDesignId', 'name', 'totalQuantity', 'initialAvailable', 'occupied', 'qslOccupied', 'available', 'anomaly'),
    'cards': ('cardId', 'batchId', 'qsoSnapshots', 'image', 'currentQsoIds'),
    'received-items': ('id', 'sequence', 'number', 'fields', 'images', 'imageHistory', 'softDeleted'),
    'received-links': None,
    'stock': None,
}


def normalized(value):
    if isinstance(value, dict):
        return {k: normalized(v) for k, v in value.items() if k not in ('version', 'cardVersion', 'receivedVersion', 'url', 'unavailableReason')}
    if isinstance(value, list):
        return [normalized(v) for v in value]
    return value


def collect(client, fixture):
    values = {}
    for name, path in fixture['paths'].items():
        value = client.call('GET', path)
        fields = FIELDS[name]
        if fields:
            value = {field: value[field] for field in fields}
        values[name] = normalized(value)
    files = {name: digest_file(client, data['path']) for name, data in fixture['files'].items()}
    return {'values': values, 'files': files}


def snapshot(client):
    fixture = env.read(FIXTURE)
    assert fixture['complete'] and not SNAPSHOT.exists()
    result = collect(client, fixture)
    assert result['files'] == {k: v['sha256'] for k, v in fixture['files'].items()}
    result['fixtureSha256'] = hashlib.sha256(FIXTURE.read_bytes()).hexdigest()
    persist(SNAPSHOT, result, exclusive=True)
    print(json.dumps({'operation': 'snapshot', 'resources': len(result['values']), 'files': len(result['files']),
                      'sha256': hashlib.sha256(SNAPSHOT.read_bytes()).hexdigest()}))


def verify(client):
    fixture, expected = env.read(FIXTURE), env.read(SNAPSHOT)
    assert expected['fixtureSha256'] == hashlib.sha256(FIXTURE.read_bytes()).hexdigest()
    actual = collect(client, fixture)
    assert actual['values'] == expected['values'], 'business snapshot differs'
    assert actual['files'] == expected['files'], 'attachment content differs'
    print(json.dumps({'operation': 'verify', 'resources': len(actual['values']), 'files': len(actual['files']),
                      'sha256': hashlib.sha256(SNAPSHOT.read_bytes()).hexdigest()}))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=['seed', 'snapshot', 'verify'])
    parser.add_argument('--profile', required=True, choices=['source', 'target', 'h2'])
    args = parser.parse_args()
    if (args.mode in ('seed', 'snapshot')) != (args.profile == 'source'):
        parser.error('seed/snapshot require source; verify requires target or h2')
    client = client_for(args.profile)
    {'seed': seed, 'snapshot': snapshot, 'verify': verify}[args.mode](client)


if __name__ == '__main__':
    main()
