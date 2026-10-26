"""Read frozen M3-05 business snapshots on isolated 8091 after M4-01 deployment.

Never changes fixture files or business records. New stock view properties are
checked explicitly; historical fields are compared without rewriting baselines.
"""
from datetime import datetime, timezone
import json
import sys

from m0_smoke import API, BASE, ROOT, STATE, request
from m1_01_smoke import write_json


CHECKS = []


def check(condition, label):
    CHECKS.append({'check': label, 'passed': bool(condition)})
    if not condition:
        raise AssertionError(label)
    print('PASS:', label, flush=True)


def read(path):
    return json.loads(path.read_text(encoding='utf-8'))


def get(path, owner):
    status, value = request('GET', path, user=owner)
    check(status == 200, 'legacy read returned 200')
    return value


def main():
    sys.stdout.reconfigure(encoding='utf-8')
    passed = False
    try:
        state = read(STATE)
        users = read(ROOT / '.dev/m2-03-fixture.json')
        assert state['base'] == users['base'] == BASE == 'http://127.0.0.1:8091'
        owner = users['users']['owner']
        plugin = get('/apis/plugin.halo.run/v1alpha1/plugins/qsl-management', state['admin'])
        check(plugin['spec']['version'] == '3.0.0-m4.1.2' and plugin['status']['phase'] == 'STARTED',
              'ordinary M4-01 package started')
        for filename in ['m3-05-fixture.json', 'm3-05-mode-fixture.json']:
            fixture = read(ROOT / '.dev' / filename)
            assert fixture['complete'] and fixture['base'] == BASE
            base = API + '/instances/' + fixture['instance']['callsignId']
            frozen = fixture['snapshot']
            for resource, plural, key in [('qsos', 'qsos', 'qsoId'), ('cards', 'cards', 'cardId')]:
                singular = 'qso' if plural == 'qsos' else 'card'
                values = frozen.get(resource) or {singular: frozen[singular]}
                for name, expected in values.items():
                    actual = get(base + '/' + plural + '/' + expected[key], owner)
                    # Withdrawn experimental M3 source flag is not part of the final card contract.
                    expected = json.loads(json.dumps(expected))
                    for item in expected.get('qsoSnapshots', []):
                        item.pop('historicalSource', None)
                    check(actual == expected, filename + ' preserves ' + name)
            expected = frozen['stock']
            actual = get(base + '/cardbatches/' + expected['batchId'], owner)
            check(actual['enabled'] is True and actual['deleted'] is False, filename + ' reads legacy stock defaults')
            check({key: actual[key] for key in expected} == expected, filename + ' preserves inventory and historical metadata')
            design = get(base + '/carddesigns/' + fixture['design']['cardDesignId'], owner)
            check(design['purpose'] == 'QSL' and design['enabled'] is True and design['deleted'] is False,
                  filename + ' reads legacy QSL design defaults')
        passed = True
    finally:
        now = datetime.now(timezone.utc)
        write_json(ROOT / ('docs/delivery/evidence/m4-01-legacy-' + now.strftime('%Y%m%dT%H%M%SZ') + '.json'),
                   {'target': 'isolated Halo 8091', 'recordedAt': now.isoformat(), 'passed': passed,
                    'checkCount': len(CHECKS), 'checks': CHECKS})


if __name__ == '__main__':
    main()
