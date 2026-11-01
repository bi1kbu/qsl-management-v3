"""Run current real-Halo probes only on the pointer-bound 8092 acceptance copy.

Ordinary artifact is restored in finally. Full responses remain private; public
results contain named checks, statuses and counts, not credentials or tokens.
"""

import argparse
from contextlib import redirect_stdout
from datetime import datetime, timezone
import hashlib
import io
import re
import json
import secrets
import sys
from urllib.parse import urlencode
import zipfile

from m0_smoke import CONSOLE, ROOT, request
from m6_05_lifecycle import restart, target, wait_plugin
from m6_05_recovery import TARGET, actors, key, write

PRIVATE = ROOT / '.dev/m7-01'
VERSION = '3.0.0-m6.5.0'


def provision():
    target()
    path = PRIVATE / 'platform-users.json'
    users = json.loads(path.read_text(encoding='utf-8')) if path.exists() else {}
    admin, _ = actors()
    for label, roles in [('owner', ['qsl-management-callsign-admin']),
                         ('target', ['qsl-management-callsign-admin']),
                         ('operator', ['qsl-management-operator']), ('viewer', [])]:
        name = 'm701-probe-' + label
        status, _ = request('GET', '/api/v1alpha1/users/' + name, user=admin, base=TARGET)
        assert status in (200, 404), 'cannot inspect dedicated probe account'
        if label not in users:
            assert status == 404, 'refusing to take over an existing account without its private fixture'
            users[label] = {'name': name, 'password': 'M701!' + secrets.token_hex(16)}
            write(path, users)
        if status == 404:
            status, _ = request('POST', CONSOLE + '/users', {**users[label], 'displayName': name,
                'email': name + '@example.invalid', 'roles': roles}, user=admin, base=TARGET)
            assert status in (200, 201), 'dedicated probe account creation failed'
    return users


def probe_query(name, users):
    parameters = {
        'M2AuditQueryProbeEndpoint-verify': {'owner': 'owner'},
        'M2ActivityProbeEndpoint-verify': {'owner': 'owner', 'operator': 'operator'},
        'M2ReferenceProbeEndpoint-verify': {'owner': 'owner', 'operator': 'operator', 'viewer': 'viewer'},
        'M2BureauProbeEndpoint-verify': {'admin': 'owner', 'operator': 'operator', 'viewer': 'viewer'},
        'M3ImportProbeEndpoint-verify': {'owner': 'owner', 'operator': 'operator'},
        'M3QsoProbeEndpoint-verify': {'owner': 'owner', 'operator': 'operator'},
    }.get(name, {})
    return '?' + urlencode({key: users[label]['name'] for key, label in parameters.items()}) if parameters else ''


def install(probe):
    target()
    jar = ROOT / 'build/libs' / f'qsl-management-{VERSION}{"-halo-test" if probe else ""}.jar'
    boundary = 'm701-' + key()
    raw = jar.read_bytes()
    if not probe:
        with zipfile.ZipFile(io.BytesIO(raw)) as archive:
            assert not any('ProbeEndpoint' in name for name in archive.namelist()), 'ordinary artifact contains probes'
    body = (f'--{boundary}\r\nContent-Disposition: form-data; name="source"\r\n\r\nFILE\r\n'
            f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{jar.name}"\r\n'
            'Content-Type: application/java-archive\r\n\r\n').encode() + raw + f'\r\n--{boundary}--\r\n'.encode()
    admin, _ = actors()
    status, response = request('POST', CONSOLE + '/plugins/qsl-management/upgrade', body, user=admin,
                               base=TARGET, content_type='multipart/form-data; boundary=' + boundary)
    if status not in (200, 201):
        write(PRIVATE / 'install-failure.json', {'status': status, 'response': response})
        raise AssertionError('acceptance artifact upload failed; private response saved')
    restart()
    wait_plugin(True, VERSION)
    print('PASS installed', 'probe' if probe else 'ordinary', 'artifact on8092:', hashlib.sha256(raw).hexdigest(), flush=True)


def probes():
    for path in sorted((ROOT / 'src/haloTest/java').rglob('*ProbeEndpoint.java')):
        source = path.read_text(encoding='utf-8')
        group = re.search(r'new GroupVersion\("([^"]+)"', source).group(1)
        routes = re.findall(r'\.POST\("([^"]+)"', source)
        for route in routes:
            if route in ('/verify', '/verify-storage', '/verify-m404'):
                yield path.stem + route.replace('/', '-'), '/apis/' + group + '/v1alpha1' + route


def run(selected=None):
    catalog = list(probes())
    if selected:
        assert set(selected) <= {name for name, _ in catalog}, 'unknown probe selection'
        catalog = [(name, path) for name, path in catalog if name in selected]
    users = provision()
    stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')
    private = PRIVATE / ('platform-' + stamp)
    private.mkdir(parents=True, exist_ok=False)
    results = []
    restored = False
    try:
        install(True)
        admin, _ = actors()
        for name, path in catalog:
            with redirect_stdout(io.StringIO()):
                status, report = request('POST', path + probe_query(name, users), user=admin, base=TARGET, timeout=300)
                if name == 'M2AuditQueryProbeEndpoint-verify' and status == 500:
                    result_status, detail = request('GET', path.rsplit('/', 1)[0] + '/result', user=admin, base=TARGET)
                    if result_status == 200:
                        report = detail
            write(private / (name + '.json'), {'status': status, 'report': report}, exclusive=True)
            passed = status == 200 and isinstance(report, dict) and report.get('passed') is True
            checks = report.get('checks', []) if isinstance(report, dict) else []
            clean_checks = []
            for check in checks:
                if isinstance(check, str):
                    clean_checks.append({'name': check, 'passed': True})
                elif isinstance(check, dict):
                    clean_checks.append({'name': check.get('name', check.get('check', check.get('label'))),
                                         **{k: check[k] for k in ('passed', 'errorType') if k in check}})
            results.append({'probe': name, 'httpStatus': status, 'passed': passed,
                            'checkCount': len(checks), 'checks': clean_checks,
                            'errorType': report.get('errorType') if isinstance(report, dict) else 'UnexpectedResponse'})
            print('PASS' if passed else 'FAIL', name, 'HTTP', status, 'checks', len(checks), flush=True)
    finally:
        install(False)
        admin, _ = actors()
        for _, path in probes():
            # An ordinary package must not retain any administrative test endpoint.
            status, _ = request('POST', path, user=admin, base=TARGET)
            assert status in (403, 404), 'test endpoint remains reachable after ordinary restore'
        restored = True
        document = {'phase': 'M7-01', 'base': TARGET, 'version': VERSION,
                    'ordinaryJarSha256': hashlib.sha256((ROOT / f'build/libs/qsl-management-{VERSION}.jar').read_bytes()).hexdigest(),
                    'passed': bool(results) and len(results) == len(catalog) and all(row['passed'] for row in results),
                    'ordinaryRestored': restored, 'probeCount': len(results),
                    'checkCount': sum(row['checkCount'] for row in results), 'results': results}
        write(ROOT / f'docs/delivery/evidence/m7-01-platform-{stamp}.json', document, exclusive=True)
        print('Platform totals:', len(results), 'probes;', sum(row['passed'] for row in results),
              'passed; ordinary restored:', restored, flush=True)
    assert document['passed'], 'platform assertions failed; ordinary artifact restored and evidence saved'


if __name__ == '__main__':
    sys.stdout.reconfigure(encoding='utf-8')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--only', nargs='+', help='rerun only named failed or affected probes')
    args = parser.parse_args()
    run(args.only)
