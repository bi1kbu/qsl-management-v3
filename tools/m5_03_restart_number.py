"""Verify continued numbering after root's actual 8091 restart, using a completed smoke fixture."""

import argparse
from contextlib import redirect_stdout
from datetime import datetime, timezone
import io
import json
import uuid

from m0_smoke import API, BASE, ROOT, STATE, request
from m5_03_smoke import write_json


parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--run', required=True)
args = parser.parse_args()
fixture = ROOT / '.dev' / f'm5-03-{args.run}-fixture.json'
source = json.loads(fixture.read_text(encoding='utf-8'))
state = json.loads(STATE.read_text(encoding='utf-8'))
users = json.loads((ROOT / '.dev/m2-03-fixture.json').read_text(encoding='utf-8'))['users']
assert source['complete'] and source['base'] == state['base'] == BASE == 'http://127.0.0.1:8091'
owner = users['owner']
target = API + '/instances/' + source['instance']['callsignId'] + '/received-items'
stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
private = ROOT / '.dev' / f'm5-03-restart-number-{stamp}.json'
command = {'requestId': str(uuid.uuid4()), 'fields': {'kind': 'OTHER', 'call': None,
    'receivedDate': '2026-10-26', 'name': '实际重启后续号验证', 'note': None}, 'images': []}
write_json(private, {'target': target, 'command': command, 'complete': False})
checks = []


def check(value, label):
    checks.append({'check': label, 'passed': bool(value)})
    assert value, label


try:
    with redirect_stdout(io.StringIO()):
        status, active = request('GET', target + '?size=100', user=owner)
        check(status == 200, 'read active numbers after actual restart')
        status, deleted = request('GET', target + '?deleted=true&size=100', user=owner)
        check(status == 200, 'read retired numbers after actual restart')
        check(active['total'] == len(active['items']) and deleted['total'] == len(deleted['items']),
              'bounded dedicated fixture enumerates every issued number')
        maximum = max(item['sequence'] for item in active['items'] + deleted['items'])
        status, result = request('POST', target, command, user=owner)
        check(status == 201 and result['sequence'] == maximum + 1,
              'actual restart continues from highest issued sequence')
        status, replay = request('POST', target, command, user=owner)
        check(status == 201 and replay == result, 'post-restart original request is idempotent')
    write_json(private, {'target': target, 'command': command, 'result': result, 'complete': True})
finally:
    write_json(ROOT / 'docs/delivery/evidence' / f'm5-03-restart-number-{stamp}.json',
               {'passed': len(checks) == 5 and all(check['passed'] for check in checks), 'checks': checks})
print('PASS: post-restart continuation and original-request replay')
