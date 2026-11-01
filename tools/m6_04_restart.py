"""Freeze retention settings, then verify after an externally performed 8091 cold restart."""
import argparse
import hashlib
import json
import subprocess
from datetime import datetime, timezone

from m0_smoke import ROOT, STATE, API, request


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--freeze', action='store_true')
    args = parser.parse_args()
    admin = json.loads(STATE.read_text(encoding='utf-8'))['admin']
    expected = json.loads((ROOT / 'docs/delivery/evidence/m6-04-build.json').read_text(encoding='utf-8'))
    status, settings = request('GET', API + '/audit/retention', user=admin)
    assert status == 200 and settings['policy']['mode'] == 'FOREVER' and not settings['auditPending']
    assert settings['lastCleanup']['status'] == 'COMPLETED' and settings['lastCleanup']['deletedDocuments'] == 0
    frozen = ROOT / '.dev/m6-04-retention-snapshot.json'
    if args.freeze:
        frozen.write_text(json.dumps(settings, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
        print('M604 retention frozen for cold restart', flush=True)
        return

    checks = []
    passed = False

    def check(ok, name):
        checks.append({'name': name, 'passed': bool(ok)})
        assert ok, name

    try:
        check(settings == json.loads(frozen.read_text(encoding='utf-8')), 'entire policy and last cleanup result survive cold restart unchanged')
        check(settings['policy']['mode'] == 'FOREVER' and not settings['auditPending'], 'final policy remains permanent with no pending maintenance audit')
        status, plugin = request('GET', '/apis/plugin.halo.run/v1alpha1/plugins/qsl-management', user=admin)
        check(status == 200 and plugin['spec']['version'] == expected['version']
              and plugin['status']['phase'] == 'STARTED', 'final ordinary package started')
        status, _ = request('POST', '/apis/console.api.qslm604probe.halo.run/v1alpha1/verify', user=admin)
        check(status == 404, 'test probe unavailable in ordinary package')
        filename = f"qsl-management-{expected['version']}.jar"
        local_hash = hashlib.sha256((ROOT / 'build/libs' / filename).read_bytes()).hexdigest()
        check(local_hash == expected['sha256'], 'ordinary artifact matches recorded build hash')
        deployed = subprocess.run(['docker', 'exec', 'qsl-m0-halo', 'sha256sum',
                                   '/root/.halo2/plugins/' + filename], check=True, capture_output=True, text=True)
        check(deployed.stdout.split()[0] == local_hash, 'actual 8091 plugin bytes match ordinary artifact')
        passed = True
    finally:
        stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
        evidence = {'passed': passed, 'version': expected['version'], 'sha256': expected['sha256'],
                    'checkCount': len(checks), 'checks': checks}
        (ROOT / 'docs/delivery/evidence' / f'm6-04-restart-{stamp}.json').write_text(
            json.dumps(evidence, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
        print('M604 restart', 'PASS' if passed else 'FAIL', len(checks), flush=True)


if __name__ == '__main__':
    main()
