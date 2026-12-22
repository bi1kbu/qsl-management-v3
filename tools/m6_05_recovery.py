"""M6-05 cold-recovery evidence; private fixtures and archives stay under .dev.

Seed only creates dedicated BI1M605 data on 8091. Backup/restore reuse the guarded
M0 cold-copy implementation. Restore never targets the source volume. Verification
reads attachment bytes from the selected origin, not saved source permalinks.
"""

import argparse
from contextlib import redirect_stdout
from datetime import datetime, timezone
import hashlib
import io
import json
import re
import sys
import time
from urllib.parse import urlsplit
from urllib.request import urlopen
import uuid

import m0_recovery as cold
from m0_smoke import API, BASE, ROOT, STATE, request
from m1_02_smoke import png_fixture, upload_fixture
from m3_02_smoke import multipart

DIRECTORY = ROOT / '.dev/m6-05'
SEED = DIRECTORY / 'fixture.json'
SNAPSHOT = DIRECTORY / 'snapshot.json'
POINTER = DIRECTORY / 'restore.json'
ARCHIVES = DIRECTORY / 'archives'
TARGET = 'http://127.0.0.1:8092'


def read(path):
    return json.loads(path.read_text(encoding='utf-8'))


def write(path, value, exclusive=False):
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open('x' if exclusive else 'w', encoding='utf-8', newline='\n') as handle:
        json.dump(value, handle, ensure_ascii=False, indent=2)
        handle.write('\n')


def key():
    return str(uuid.uuid4())


def actors():
    return (read(STATE)['admin'], read(ROOT / '.dev/m2-03-fixture.json')['users']['owner'])


def call(method, path, actor, body=None, base=BASE, statuses=(200,), content_type='application/json'):
    status, value = request(method, path, body, user=actor, base=base, content_type=content_type)
    if status not in statuses:
        write(DIRECTORY / 'failure.json', {'method': method, 'path': path, 'status': status, 'body': value})
        raise RuntimeError(f'M605 {method}: unexpected HTTP {status}; private details saved')
    return value


def wait_task(path, actor, base=BASE, allowed=('COMPLETED',), seconds=55):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        value = call('GET', path, actor, base=base)
        if value['state'] in allowed:
            return value
        if value['state'] == 'PAUSED':
            write(DIRECTORY / 'paused.json', value)
            raise AssertionError('unexpected pause; private details saved')
        time.sleep(0.4)
    raise TimeoutError('dedicated task did not finish within bounded wait')


def seed():
    admin, owner = actors()
    f = {'base': BASE, 'complete': False, 'paths': [], 'attachments': {}, 'createdAt': datetime.now(timezone.utc).isoformat()}
    write(SEED, f, exclusive=True)

    def remember(path):
        if path not in f['paths']:
            f['paths'].append(path)
        write(SEED, f)

    def create(resource, body, global_resource=False):
        parent = API if global_resource else scope
        value = call('POST', parent + '/' + resource, owner if not global_resource else admin,
                     {'requestId': key(), **body}, statuses=(200, 201))
        field = {'qsos': 'qsoId', 'carddesigns': 'cardDesignId', 'cardbatches': 'batchId', 'cards': 'cardId'}.get(resource, 'id')
        remember(parent + '/' + resource + '/' + value[field])
        return value

    instance = call('POST', API + '/instances', owner, {'requestId': key(), 'callsign': 'BI1M605'}, statuses=(201,))
    f['callsignId'] = instance['callsignId']
    f['activityId'] = instance['defaultActivity']['activityId']
    scope = API + '/instances/' + f['callsignId']
    remember(scope)
    remember(scope + '/activities/' + f['activityId'])

    suffix = uuid.uuid4().hex[:10]
    create('equipment-models', {'category': 'RIG', 'brand': 'M605', 'model': 'Recovery-' + suffix,
                              'aliases': ['恢复型号-' + suffix], 'ratedPower': '100'}, True)
    profile = create('shared-profiles', {'subject': 'JA1R' + suffix.upper(), 'note': '恢复中文档案', 'email': None}, True)
    create('bureaus', {'name': 'M605恢复卡片局', 'country': '中国', 'recipient': '验收收件组',
                       'addressLine1': '北京市', 'addressLine2': '恢复样本地址',
                       'enabled': True, 'verifiedAt': None}, True)
    profile_path = API + '/shared-profiles/' + profile['id']
    call('POST', profile_path + '/candidates', admin,
         {'version': profile['version'], 'field': 'QTH', 'value': '北京恢复候选', 'source': 'M605'})

    image_names = []
    for color in ((180, 10, 20), (20, 30, 180)):
        raw = png_fixture(*color)
        with redirect_stdout(io.StringIO()):
            image = upload_fixture(owner, raw, 'image/png', 'png')
        name = image['metadata']['name']
        f['attachments'][name] = {'path': urlsplit(image['status']['permalink']).path,
                                  'sha256': hashlib.sha256(raw).hexdigest()}
        image_names.append(name)
        write(SEED, f)

    qsos = [create('qsos', {'activityId': f['activityId'], 'qsoDate': '2026-11-01', 'timeOn': f'01:{n:02d}',
                           'stationCallsign': 'BI1M605', 'call': 'JA1M605', 'mode': 'SSB', 'band': '20m',
                           'myCity': '北京', 'qth': '东京', 'details': {'comment': '恢复中文原文'}}) for n in range(2)]
    design_input = {'name': 'M605历史图片', 'purpose': 'QSL', 'qsoCapacity': 1, 'designVersion': '原版',
                    'enabled': True, 'imageAttachmentName': image_names[0]}
    design = create('carddesigns', design_input)
    second_design = create('carddesigns', {**design_input, 'name': 'M605排序副款'})
    batch = create('cardbatches', {'cardDesignId': design['cardDesignId'], 'name': 'M605恢复库存',
                                  'totalQuantity': 10, 'initialAvailable': 10})
    card = create('cards', {'batchId': batch['batchId'], 'qsoIds': [qsos[0]['qsoId']]})
    f['cardId'], f['batchId'], f['designId'] = card['cardId'], batch['batchId'], design['cardDesignId']
    order_path = scope + '/carddesign-order'
    order = call('GET', order_path, owner)
    call('PUT', order_path, owner, {'version': order['version'],
                                   'designIds': [second_design['cardDesignId'], design['cardDesignId']]})
    remember(order_path)

    # A real paused task: its stock/design snapshot becomes outdated after preview.
    task = create('card-builds', {'batchId': batch['batchId'], 'scope': 'SELECTED',
                                 'qsoIds': [qsos[1]['qsoId']], 'filters': None})
    task_path = scope + '/card-builds/' + task['id']
    design = call('PUT', scope + '/carddesigns/' + design['cardDesignId'], owner,
                  {**design_input, 'version': design['version'], 'imageAttachmentName': image_names[1], 'designVersion': '换图版'})
    task = call('POST', task_path + '/confirm', owner,
                {'version': task['version'], 'designVersion': design['version'], 'batchVersion': batch['version']})
    assert task['state'] == 'PAUSED', 'changed design must pause, not silently replace the preview'
    f['pausedBuild'] = task['id']
    remember(task_path + '/items?page=1&size=100')

    item = create('received-items', {'fields': {'kind': 'QSL', 'call': 'JA1M605', 'receivedDate': '2026-11-01',
                                              'name': None, 'note': '中文实物原文'},
                                      'images': [{'attachmentName': image_names[0], 'side': 'FRONT', 'purpose': '历史正面'}]})
    item_path = scope + '/received-items/' + item['id']
    item = call('PUT', item_path, owner, {'version': item['version'], 'fields': item['fields'],
                'images': [{'attachmentName': image_names[1], 'side': 'BACK', 'purpose': '当前背面'}]})
    call('POST', item_path + '/card-links', owner, {'requestId': key(), 'cardId': card['cardId'],
                                                   'cardVersion': card['version'], 'receivedVersion': item['version'], 'reason': None})
    remember(item_path + '/card-links')
    deleted = create('received-items', {'fields': {'kind': 'OTHER', 'receivedDate': '2026-11-01',
                                                 'name': '已软删最高编号', 'note': '编号不回收'}, 'images': []})
    finish_seed(f, deleted['id'])


def finish_seed(f, deleted_id):
    """Complete original-file preparation without recreating prior test objects."""
    assert not f['complete']
    _, owner = actors()
    scope = API + '/instances/' + f['callsignId']

    def remember(path):
        if path not in f['paths']:
            f['paths'].append(path)
        write(SEED, f)

    deleted = call('GET', scope + '/received-items/' + deleted_id, owner)
    if not deleted['softDeleted']:
        call('POST', scope + '/received-items/' + deleted_id + '/soft-delete', owner, {'version': deleted['version']})
    f['highestNumber'] = deleted['number']
    write(SEED, f)

    def adi(fields):
        return ('M605 recovery\n<ADIF_VER:5>3.1.6<EOH>' + ''.join(f'<{name}:{len(value)}>{value}' for name, value in fields.items()) + '<EOR>').encode('utf-8')

    fields = {'STATION_CALLSIGN': 'BI1M605', 'CALL': 'JA1IMPORT', 'QSO_DATE': '20261101',
              'TIME_ON': '030000', 'MODE': 'SSB', 'BAND': '20m'}
    files = [('ADI', 'recovery.adi', adi(fields)),
             ('ADI_UTF8', 'recovery-utf8.adi', adi({**fields, 'TIME_ON': '030100', 'QTH': '北京', 'APP_QSL_RECOVERY': '中文扩展'})),
             ('ADX', 'recovery.adx', ('<?xml version="1.0" encoding="UTF-8"?><ADX><HEADER><ADIF_VER>3.1.6</ADIF_VER></HEADER>'
                '<RECORDS><RECORD>' + ''.join(f'<{name}>{value}</{name}>' for name, value in
                    {**fields, 'TIME_ON': '030200', 'QTH_INTL': '北京'}.items())
                + '</RECORD></RECORDS></ADX>').encode('utf-8'))]
    for format_name, filename, raw in files:
        body, content_type = multipart(raw, filename, format_name)
        imported = call('POST', scope + '/imports', owner, body, statuses=(200, 201), content_type=content_type)
        import_path = scope + '/imports/' + imported['id']
        remember(import_path)
        preview = call('GET', import_path + '/preview?format=' + format_name + '&page=1&size=100', owner)
        write(DIRECTORY / 'preview.json', preview)
        call('POST', import_path + '/confirm', owner, {'version': imported['version'], 'format': format_name,
                  'activityId': None, 'sourceLabel': 'M605完整恢复', 'acknowledgeMissingIdentity': True})
        wait_task(import_path, owner)
        remember(import_path + '/entries?page=1&size=100')
        info = call('GET', import_path + '/original', owner)
        remember(import_path + '/original')
        f['attachments']['import-' + imported['id']] = {'path': urlsplit(info['permalink']).path,
                                                       'sha256': hashlib.sha256(raw).hexdigest()}
        write(SEED, f)
    f['complete'] = True
    write(SEED, f)
    print('PASS M605 dedicated fixtures, paused build, originals and retained image references')


def snapshot():
    admin, owner = actors()
    f = read(SEED)
    assert f['complete'] and not SNAPSHOT.exists()
    values = {path: call('GET', path, admin if path.startswith(API + '/shared-') or
                         path.startswith(API + '/equipment-') else owner) for path in f['paths']}
    for path in read(ROOT / '.dev/m6-04-tasks.json')['frozen']:
        values[path] = call('GET', path, owner)
    snap = {'base': BASE, 'version': call('GET', '/apis/plugin.halo.run/v1alpha1/plugins/qsl-management', admin)['spec']['version'],
            'fixtureSha256': hashlib.sha256(SEED.read_bytes()).hexdigest(), 'values': values, 'attachments': f['attachments']}
    verify_files(snap, BASE)
    write(SNAPSHOT, snap, exclusive=True)
    print('PASS frozen controlled API responses:', len(values))


def verify_files(snap, base):
    for row in snap['attachments'].values():
        assert row['path'].startswith('/upload/') and not row['path'].startswith('//')
        with urlopen(base + row['path'], timeout=30) as response:
            assert response.status == 200 and hashlib.sha256(response.read()).hexdigest() == row['sha256']


def verify(base):
    admin, owner = actors()
    snap = read(SNAPSHOT)
    assert hashlib.sha256(SEED.read_bytes()).hexdigest() == snap['fixtureSha256']
    for path, expected in snap['values'].items():
        actual = call('GET', path, admin if path.startswith(API + '/shared-') or path.startswith(API + '/equipment-') else owner, base=base)
        if actual != expected:
            write(DIRECTORY / 'mismatch.json', {'path': path, 'expected': expected, 'actual': actual})
            raise AssertionError('restored API response differs; private details saved')
    verify_files(snap, base)
    print('PASS exact controlled API responses and files:', len(snap['values']), len(snap['attachments']), base)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=['seed', 'finish-seed', 'snapshot', 'backup', 'restore', 'verify'])
    parser.add_argument('--base', choices=[BASE, TARGET], default=TARGET)
    args = parser.parse_args()
    if args.mode == 'seed':
        seed()
    elif args.mode == 'finish-seed':
        f = read(SEED)
        item_path = next(path for path in reversed(f['paths']) if re.search('/received-items/[^/]+$', path))
        finish_seed(f, item_path.rsplit('/', 1)[1])
    elif args.mode == 'snapshot':
        snapshot()
    elif args.mode == 'backup':
        cold.backup(recovery=ARCHIVES, pointer=POINTER, snapshot=SNAPSHOT, run_prefix='m6-05-',
                    verify_source_files=True, ensure_source_ready=True)
    elif args.mode == 'restore':
        cold.restore(recovery=ARCHIVES, pointer_file=POINTER, name_prefix='qsl-m6-05-', recovery_label='qsl.m6-05')
    else:
        verify(args.base)


if __name__ == '__main__':
    sys.stdout.reconfigure(encoding='utf-8')
    main()
