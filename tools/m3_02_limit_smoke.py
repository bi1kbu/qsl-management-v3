"""Verify the agreed 16 MiB import boundary against isolated Halo 8091 only."""
from datetime import datetime, timezone
import hashlib
import json
import sys
import uuid

from m0_smoke import API, BASE, ROOT, STATE, request
from m1_01_smoke import write_json
from m3_02_smoke import multipart

LIMIT = 16 * 1024 * 1024
CHECKS = []


def check(value, label):
    CHECKS.append({'check': label, 'passed': bool(value)})
    assert value, label
    print('PASS:', label, flush=True)


def main():
    sys.stdout.reconfigure(encoding='utf-8')
    state = json.loads(STATE.read_text(encoding='utf-8'))
    source = json.loads((ROOT / '.dev/m2-03-fixture.json').read_text(encoding='utf-8'))
    fixture = json.loads((ROOT / '.dev/m3-02-fixture.json').read_text(encoding='utf-8'))
    assert state['base'] == source['base'] == BASE == 'http://127.0.0.1:8091'
    assert fixture['complete']
    owner, admin = source['users']['owner'], state['admin']
    base = API + '/instances/' + fixture['instanceId'] + '/imports'
    suffix = b'<PROGRAMID:9>M302LIMIT<EOH><CALL:6>BG4LIM<QSO_DATE:8>20261023<TIME_ON:4>1745<STATION_CALLSIGN:7>BI1M302<MODE:3>FT8<EOR>'
    raw = b'M302 file limit verification ' + b' ' * (LIMIT - len(suffix) - 29) + suffix
    # The leading comment is intentional; the only QSO stays small while the original is 16 MiB.
    assert len(raw) == LIMIT
    oversized = raw + b' '
    status, before = request('GET', base + '?page=1&size=20', user=owner)
    check(status == 200, 'read batch count before oversized upload')
    body, content_type = multipart(oversized, 'm302-over-limit.adi', 'ADI')
    status, error = request('POST', base, body, user=owner, content_type=content_type)
    check(status == 413 and '16 MiB' in error.get('message', '') and '拆分' in error.get('message', ''),
          '16 MiB plus one byte returns explicit HTTP 413 split instruction')
    status, after = request('GET', base + '?page=1&size=20', user=owner)
    check(status == 200 and after['total'] == before['total'], 'oversized upload creates no batch')
    sha = hashlib.sha256(oversized).hexdigest()
    identity = (fixture['instanceId'] + ':' + sha).encode('utf-8')
    attachment = 'qsl-source-' + str(uuid.UUID(bytes=hashlib.md5(identity).digest(), version=3))
    status, _ = request('GET', '/apis/storage.halo.run/v1alpha1/attachments/' + attachment, user=admin)
    check(status == 404, 'oversized upload creates no source attachment')
    body, content_type = multipart(raw, 'm302-limit.adi', 'ADI')
    status, batch = request('POST', base, body, user=owner, content_type=content_type)
    check(status == 200 and batch['sha256'] == hashlib.sha256(raw).hexdigest(),
          'exactly 16 MiB original is accepted without changing its bytes')
    write_json(ROOT / '.dev/m3-02-limit-fixture.json', {
        'base': BASE, 'instanceId': fixture['instanceId'], 'batchId': batch['id'],
        'attachmentName': batch['attachmentName'], 'sha256': batch['sha256']})
    status, info = request('GET', base + '/' + batch['id'] + '/original', user=owner)
    check(status == 200 and info['fileExists'] and info['fileSize'] == LIMIT,
          'native original metadata reports exactly 16777216 bytes')
    status, preview = request('GET', base + '/' + batch['id'] + '/preview?format=ADI&page=1&size=20', user=owner)
    check(status == 200 and preview['total'] == 1 and not preview['issues'] and preview['invalid'] == 0,
          'exactly 16 MiB original can be read and parsed for preview')


if __name__ == '__main__':
    passed = False
    try:
        main()
        passed = True
    except Exception as error:
        print('FAIL:', type(error).__name__, flush=True)
    finally:
        write_json(ROOT / 'docs/delivery/evidence/m3-02-file-limit.json', {
            'recordedAt': datetime.now(timezone.utc).isoformat(), 'target': 'isolated Halo 8091',
            'maxOriginalBytes': LIMIT, 'passed': passed, 'checks': CHECKS})
    if not passed:
        raise SystemExit(1)
