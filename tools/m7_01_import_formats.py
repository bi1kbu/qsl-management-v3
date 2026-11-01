"""Native ADI/UTF-8 ADI/ADX originals, extension export and removal boundaries."""

from datetime import datetime, timezone
from hashlib import sha256
import json
import time
from urllib.parse import urlsplit

from m0_smoke import API, ROOT, request
from m3_02_smoke import multipart
from m6_05_lifecycle import target, wait_plugin
from m6_05_recovery import TARGET, actors, key, write
from m7_01_platform import VERSION


def run():
    target()
    wait_plugin(True, VERSION)
    admin, _ = actors()
    owner = json.loads((ROOT / '.dev/m7-01/platform-users.json').read_text(encoding='utf-8'))['owner']
    stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')
    folder = ROOT / '.dev/m7-01' / ('import-formats-' + stamp)
    folder.mkdir(parents=True, exist_ok=False)
    checks, trace, completed = [], [], False

    def check(value, label):
        checks.append({'check': label, 'passed': bool(value)})
        assert value, label
        print('PASS:', label, flush=True)

    def call(method, path, body=None, actor=owner, expected=(200,), content_type='application/json'):
        status, result = request(method, path, body, user=actor, base=TARGET, content_type=content_type)
        trace.append({'method': method, 'path': path, 'status': status, 'response': result})
        check(status in expected, method + ' import-format request: HTTP ' + str(status))
        return result

    def adi(call_sign, minute, qth, field_type, field_value):
        fields = {'CALL': call_sign, 'STATION_CALLSIGN': 'BI1M701IMPORT', 'QSO_DATE': '20261101',
                  'TIME_ON': '09' + minute, 'MODE': 'SSB', 'BAND': '20m', 'QTH': qth}
        text = 'M701 generated original\n<ADIF_VER:5>3.1.8<EOH>\n'
        text += ''.join(f'<{name}:{len(value)}>{value}' for name, value in fields.items())
        text += f'<APP_M701_TAG:{len(field_value)}:{field_type}>{field_value}<EOR>'
        return text.encode('utf-8')

    try:
        instance = call('POST', API + '/instances', {'requestId': key(), 'callsign': 'BI1M701IMPORT'}, expected=(201,))
        prefix = API + '/instances/' + instance['callsignId']
        imports = prefix + '/imports'
        originals, qsos = [], []
        adx = ('<?xml version="1.0" encoding="UTF-8"?><ADX><HEADER><ADIF_VER>3.1.8</ADIF_VER></HEADER>'
               '<RECORDS><RECORD><CALL>BG1M701C</CALL><STATION_CALLSIGN>BI1M701IMPORT</STATION_CALLSIGN>'
               '<QSO_DATE>20261101</QSO_DATE><TIME_ON>0902</TIME_ON><MODE>SSB</MODE><BAND>20m</BAND>'
               '<QTH_INTL>上海</QTH_INTL></RECORD></RECORDS></ADX>').encode('utf-8')
        for fmt, raw in [('ADI', adi('BG1M701A', '00', 'Beijing', 'S', 'KEEP')),
                         ('ADI_UTF8', adi('BG1M701B', '01', '北京', 'N', '5')), ('ADX', adx)]:
            body, media = multipart(raw, 'm701-' + fmt + ('.adx' if fmt == 'ADX' else '.adi'), fmt)
            batch = call('POST', imports, body, expected=(200, 201), content_type=media)
            path = imports + '/' + batch['id']
            preview = call('GET', path + '/preview?format=' + fmt + '&page=1&size=20')
            check(preview['total'] == 1 and preview['invalid'] == 0 and not preview['issues'], fmt + ' preview preserves valid record')
            original = call('GET', path + '/original')
            check(original['attachmentExists'] and original['fileExists'] and original['fileSize'] == len(raw)
                  and batch['sha256'] == sha256(raw).hexdigest(), fmt + ' original metadata and hash match uploaded bytes')
            parsed = urlsplit(original['permalink'])
            assert parsed.hostname in (None, 'localhost', '127.0.0.1') and parsed.port in (None, 8092)
            downloaded = call('GET', parsed.path, actor=None)
            check(downloaded.encode('utf-8') == raw, fmt + ' public local attachment retains exact original bytes')
            replay = call('POST', imports, body, expected=(200, 201), content_type=media)
            check(replay['id'] == batch['id'], fmt + ' identical bytes reuse existing batch')
            call('POST', path + '/confirm', {'version': batch['version'], 'format': fmt, 'activityId': None,
                 'sourceLabel': 'M701 formats', 'acknowledgeMissingIdentity': True})
            deadline = time.monotonic() + 40
            while time.monotonic() < deadline:
                current = call('GET', path)
                if current['state'] == 'COMPLETED':
                    break
                assert current['state'] in ('PREPARING', 'RUNNING')
                time.sleep(0.5)
            check(current['state'] == 'COMPLETED' and current['counts'].get('IMPORTED') == 1, fmt + ' completes one durable import')
            entries = call('GET', path + '/entries?page=1&size=20')['items']
            qsos.append(call('GET', prefix + '/qsos/' + entries[0]['qsoId']))
            originals.append((path, current, entries))
        check(qsos[0]['qth'] == 'Beijing' and qsos[1]['qth'] == '北京'
              and (qsos[1].get('details') or {}).get('qthIntl') is None and qsos[2]['details']['qthIntl'] == '上海',
              'ordinary Unicode and independent international fields remain distinct')
        selected = {'scope': 'SELECTED', 'qsoIds': [qsos[0]['qsoId']], 'format': 'ADI', 'corrections': [],
                    'filters': {'deleted': False}, 'versions': [], 'acknowledgeOmissions': True}
        shown = call('POST', prefix + '/exports/preview', selected)
        exported = call('POST', prefix + '/exports/download', {**selected, 'versions': shown['versions'], 'acknowledgeOmissions': True})
        check('<APP_M701_TAG:4:S>KEEP' in exported, 'imported application field survives ordinary ADI export')
        conflict = call('POST', prefix + '/exports/preview', {**selected, 'qsoIds': [row['qsoId'] for row in qsos[:2]]})
        check(not conflict['canDownload'] and any(row['blocking'] for row in conflict['issues']),
              'same-name application fields with conflicting types block a combined export')
        before_count = call('GET', imports)['total']
        body, media = multipart(b'A' * (16 * 1024 * 1024 + 1), 'm701-too-large.adi', 'ADI')
        call('POST', imports, body, expected=(413,), content_type=media)
        check(call('GET', imports)['total'] == before_count, 'oversized import creates no batch')
        path, batch, before_entries = originals[0]
        attachment = '/apis/storage.halo.run/v1alpha1/attachments/' + batch['attachmentName']
        call('DELETE', attachment, expected=(403,))
        call('DELETE', attachment, actor=admin, expected=(200, 202, 204))
        deadline = time.monotonic() + 15
        while time.monotonic() < deadline:
            missing = call('GET', path + '/original')
            if not missing['attachmentExists'] and not missing['fileExists']:
                break
            time.sleep(0.25)
        check(not missing['attachmentExists'] and not missing['fileExists'], 'superuser-deleted original is explicitly reported missing')
        check(call('GET', path + '/entries?page=1&size=20')['items'] == before_entries
              and call('GET', prefix + '/qsos/' + qsos[0]['qsoId']) == qsos[0],
              'original deletion preserves imported result, original fields and QSO version')
        completed = True
    finally:
        write(folder / 'http.json', trace)
        passed = completed and all(row['passed'] for row in checks)
        write(ROOT / 'docs/delivery/evidence' / ('m7-01-import-formats-' + stamp + '.json'),
              {'base': TARGET, 'version': VERSION, 'passed': passed, 'checks': checks})
        print('M701 import formats:', len(checks), 'PASS' if passed else 'FAIL', flush=True)


if __name__ == '__main__':
    run()
