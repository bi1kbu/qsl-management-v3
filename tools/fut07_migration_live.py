"""Bounded 8097-only migration rehearsal helpers; private records never enter stdout."""
import argparse
from collections import Counter
import hashlib
import json
from pathlib import Path
import re
import secrets
import time
import zipfile

import fut07_native_restore as native
import fut07_restore_env as env

RUN = '20261113t035557z-3de2736d8a79'
ROOT = Path(__file__).resolve().parents[1]
PRIVATE = ROOT / '.dev/fut07-live-20261115'
CREDS = ROOT / '.dev/fut07-restore/local-test-account-20261115.json'
PLUGIN = '/apis/plugin.halo.run/v1alpha1/plugins/qsl-management'
CONSOLE = '/apis/api.console.halo.run/v1alpha1'
API = '/apis/console.api.qsl.halo.run/v1alpha1/v2-migration'


def admin():
    native.guarded(RUN)
    value = json.loads(CREDS.read_text(encoding='utf-8'))
    native.require(value['base'] == env.BASE, 'Only approved localhost test credentials are allowed')
    return env.Client({'name': value['username'], 'password': value['password']})


def record(name, value):
    PRIVATE.mkdir(parents=True, exist_ok=True)
    native.save(PRIVATE / name, value, exclusive=True)


def upgrade():
    path = ROOT / 'build/libs/qsl-management-3.0.0-rc.37.jar'
    attempt = PRIVATE / 'upgrade.json'
    native.require(not attempt.exists(), 'Upgrade already attempted; inspect status, never retry blindly')
    payload = path.read_bytes()
    with zipfile.ZipFile(path) as archive:
        descriptor = archive.read('plugin.yaml').decode('utf-8')
        native.require(re.search(r'(?m)^  name:\s*["\']?qsl-management["\']?\s*$', descriptor)
                       and '3.0.0-rc.37' in descriptor, 'Unexpected plugin package')
        native.require(not any('probe' in name.lower() for name in archive.namelist()), 'Only ordinary package allowed')
    session = admin()
    before = session.call('GET', PLUGIN)
    native.require(before['spec']['version'] == '2.3.35', 'Expected restored old plugin before first upgrade')
    p, _ = native.guarded(RUN)
    native.require(native.sql_read(p, "SELECT COUNT(*) FROM extensions WHERE name LIKE '/registry/qsl-management-v3.bi1kbu.com/%'") == '0',
                   'Migration target is no longer empty')
    record('upgrade.json', {'startedAt': native.stamp(), 'runId': RUN,
                           'sha256': hashlib.sha256(payload).hexdigest(), 'beforeVersion': '2.3.35'})
    session.call('PUT', CONSOLE + '/plugins/qsl-management/plugin-state', {'enable': False})
    stopped = False
    for _ in range(20):
        plugin = session.call('GET', PLUGIN)
        if not plugin['spec']['enabled'] and plugin.get('status', {}).get('phase') == 'DISABLED':
            stopped = True
            break
        time.sleep(1)
    native.require(stopped, 'Old plugin did not stop; upgrade refused')
    boundary = 'fut07-' + secrets.token_hex(16)
    body = (f'--{boundary}\r\nContent-Disposition: form-data; name="source"\r\n\r\nFILE\r\n'
            f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{path.name}"\r\n'
            'Content-Type: application/java-archive\r\n\r\n').encode('utf-8')
    body += payload + f'\r\n--{boundary}--\r\n'.encode('ascii')
    status, _ = session.raw('POST', CONSOLE + '/plugins/qsl-management/upgrade', body,
                           media='multipart/form-data; boundary=' + boundary, timeout=40)
    record('upgrade-response.json', {'status': status, 'at': native.stamp()})
    native.require(status in (200, 201), 'Upgrade returned a non-success status; inspect before any retry')
    status_report()


def status_report():
    session = admin()
    plugin = session.call('GET', PLUGIN)
    status, migration = session.raw('GET', API, timeout=20)
    summary = {'version': plugin['spec']['version'], 'enabled': plugin['spec']['enabled'],
               'phase': plugin.get('status', {}).get('phase'), 'migrationHttp': status}
    if status == 200:
        summary['maintaining'] = migration['maintaining']
        summary['jobs'] = [{key: job.get(key) for key in ('id', 'state', 'completed', 'total', 'reason')}
                           for job in migration['jobs']]
    print(json.dumps(summary, ensure_ascii=False))


def enable():
    session = admin()
    plugin = session.call('GET', PLUGIN)
    native.require(plugin['spec']['version'] == '3.0.0-rc.37', 'Unexpected installed version')
    if not plugin['spec']['enabled']:
        session.call('PUT', CONSOLE + '/plugins/qsl-management/plugin-state', {'enable': True})
    status_report()


def snapshot(label):
    native.require(re.fullmatch('[a-z0-9-]+', label), 'Invalid evidence label')
    p, _ = native.guarded(RUN)
    old = native.database_objects(p)
    rows = native.sql_read(p, "SET SESSION TRANSACTION READ ONLY; START TRANSACTION; "
        "SELECT name, HEX(data), version FROM extensions WHERE name LIKE '/registry/qsl-management-v3.bi1kbu.com/%' ORDER BY name; COMMIT;")
    new = {}
    for row in rows.splitlines():
        name, content, version = row.split('\t')
        raw = bytes.fromhex(content)
        new[name] = {'data': json.loads(raw.decode('utf-8')), 'version': int(version),
                     'sha256': hashlib.sha256(raw).hexdigest()}
    original = native.source_objects()
    changed = sum(1 for name, data in original.items()
                  if name not in old or native.comparable(old[name]['data']) != native.comparable(data))
    summary = {'at': native.stamp(), 'oldCount': len(old), 'oldChanged': changed,
               'newCounts': dict(Counter(item['data']['kind'] for item in new.values()))}
    record(label + '.json', {'summary': summary, 'old': old, 'new': new})
    print(json.dumps(summary, ensure_ascii=False))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=['upgrade', 'status', 'enable', 'snapshot'])
    parser.add_argument('--label')
    args = parser.parse_args()
    if args.action == 'snapshot':
        snapshot(args.label)
    else:
        {'upgrade': upgrade, 'status': status_report, 'enable': enable}[args.action]()
