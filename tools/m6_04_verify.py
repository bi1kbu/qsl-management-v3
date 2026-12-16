"""M6-04 HTTP/platform checks against the isolated 8091 Halo; no live retention edits."""
import argparse
from contextlib import redirect_stdout
from datetime import date, datetime, timedelta, timezone
import io
import json

from m0_smoke import API, BASE, ROOT, STATE, request
from m5_03_smoke import write_json


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--probe', action='store_true')
    args = parser.parse_args()
    state = json.loads(STATE.read_text(encoding='utf-8'))
    assert state['base'] == BASE == 'http://127.0.0.1:8091'
    admin = state['admin']
    checks = []

    def call(method, path, body=None, expected=200, user=None):
        with redirect_stdout(io.StringIO()):
            status, value = request(method, path, body, user=user or admin)
        checks.append({'check': method + ' ' + path, 'expected': expected, 'status': status, 'passed': status == expected})
        assert status == expected, f'{method} {path}: {status}'
        return value

    def check(value, name):
        checks.append({'check': name, 'passed': bool(value)})
        assert value, name

    passed = False
    report = None
    try:
        plugin = call('GET', '/apis/plugin.halo.run/v1alpha1/plugins/qsl-management')
        check(plugin['spec']['version'] == '3.0.0-m6.4.3' and plugin['status']['phase'] == 'STARTED', 'current package started')
        if args.probe:
            report = call('POST', '/apis/console.api.qslm604probe.halo.run/v1alpha1/verify')
            check(report.get('passed'), 'real Halo retention and occurrence-date index probe')
        else:
            path = API + '/audit/retention'
            before = call('GET', path)
            check(before['policy']['mode'] == 'FOREVER', 'live policy remains forever')
            preview = call('POST', path + '/preview', {'mode': 'DAYS', 'days': 7})
            check(preview['keepFrom'] == (date.fromisoformat(preview['today']) - timedelta(days=6)).isoformat(), 'UTC seven-day inclusive boundary')
            for policy in ({'mode': 'DAYS', 'days': 0}, {'mode': 'DAYS', 'days': -1},
                           {'mode': 'DAYS', 'days': 1.5}, {'mode': 'DAYS', 'days': 1000000}, {'mode': 'DAYS', 'days': '7'},
                           {'mode': 'DAYS'}, {'mode': 'FOREVER', 'days': 7}, {}):
                call('POST', path + '/preview', policy, expected=400)
            call('PUT', path, {'version': before['version'] + 1000, 'previewDate': preview['today'],
                              'policy': {'mode': 'DAYS', 'days': 7}}, expected=409)
            call('PUT', path, {'version': before['version'], 'previewDate': preview['today'],
                              'policy': {'mode': 'DAYS', 'days': 1000000}}, expected=400)
            call('POST', path + '/cleanup', {'version': before['version']}, expected=409)
            owner = json.loads((ROOT / '.dev/m2-03-fixture.json').read_text(encoding='utf-8'))['users']['owner']
            for method, suffix, body in [('GET', '', None), ('POST', '/preview', {'mode': 'DAYS', 'days': 7}),
                                         ('PUT', '', {'version': before['version'], 'previewDate': preview['today'],
                                                      'policy': {'mode': 'DAYS', 'days': 7}}),
                                         ('POST', '/cleanup', {'version': before['version']}),
                                         ('POST', '/retry-audit', None)]:
                call(method, path + suffix, body, expected=403, user=owner)
            call('GET', '/apis/qsl-management-v3.bi1kbu.com/v1alpha1/auditretentions/audit-retention', expected=403)
            call('GET', API + '/audit?from=0000-01-01&to=9999-12-31&page=1&size=1')
            check(call('GET', path) == before, 'invalid and unauthorized requests did not change live policy')
        passed = True
    finally:
        stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
        mode = 'platform' if args.probe else 'http'
        write_json(ROOT / 'docs/delivery/evidence' / f'm6-04-{mode}-{stamp}.json',
                   {'passed': passed, 'checkCount': len(checks), 'checks': checks, 'platform': report})
        print('M604', mode, 'PASS' if passed else 'FAIL', len(checks), flush=True)
        if report and not report.get('passed'):
            print(report.get('errorType'), report.get('error'), flush=True)


if __name__ == '__main__':
    main()
