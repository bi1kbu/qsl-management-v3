"""Run the explicit M3-01 test-artifact probe on isolated Halo 8091 only."""
import argparse
from datetime import datetime, timezone
import json
import sys
from urllib.parse import urlencode

from m0_smoke import BASE, ROOT, STATE, request
from m1_01_smoke import write_json


def main():
    sys.stdout.reconfigure(encoding='utf-8')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=('run', 'result'))
    args = parser.parse_args()
    state = json.loads(STATE.read_text(encoding='utf-8'))
    source = json.loads((ROOT / '.dev/m2-03-fixture.json').read_text(encoding='utf-8'))
    assert state['base'] == source['base'] == BASE == 'http://127.0.0.1:8091'
    base = '/apis/console.api.qslm3qsoprobe.halo.run/v1alpha1'
    if args.mode == 'run':
        path = base + '/verify?' + urlencode({name: source['users'][name]['name'] for name in ('owner', 'operator')})
        status, report = request('POST', path, user=state['admin'])
    else:
        status, report = request('GET', base + '/result', user=state['admin'])
    if status != 200:
        status, report = request('GET', base + '/result', user=state['admin'])
    write_json(ROOT / '.dev/m3-01-platform.json', report)
    assert status == 200 and isinstance(report, dict), 'probe report unavailable; no re-execution performed'
    public = {'origin': BASE, 'recordedAt': datetime.now(timezone.utc).isoformat(),
              'passed': report.get('passed', False), 'actualJvmRestartVerified': False,
              'checks': report.get('checks', [])}
    write_json(ROOT / 'docs/delivery/evidence/m3-01-platform.json', public)
    for check in public['checks']:
        print('PASS:' if check.get('passed') else 'FAIL:', check.get('label'))
    if not public['passed']:
        raise SystemExit(1)


if __name__ == '__main__':
    main()
