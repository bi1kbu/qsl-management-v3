"""Current import/merge/fill and export workflows in separate fresh 8092 fixtures."""

import argparse
from datetime import datetime, timezone
import json

import m3_01_smoke
import m3_03_smoke
import m3_04_smoke
import m4_02_smoke
from m0_smoke import ROOT, request
from m6_05_lifecycle import target, wait_plugin
from m6_05_recovery import TARGET, actors, write
from m7_01_platform import VERSION


def run(names):
    target()
    wait_plugin(True, VERSION)
    admin, _ = actors()
    users = json.loads((ROOT / '.dev/m7-01/platform-users.json').read_text(encoding='utf-8'))
    succeeded = True
    for name, module in [('qso-fields', m3_01_smoke), ('merge-fill', m3_03_smoke), ('export', m3_04_smoke), ('card-build', m4_02_smoke)]:
        if name not in names:
            continue
        stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')
        folder = ROOT / '.dev/m7-01' / (name + '-' + stamp)
        folder.mkdir(parents=True, exist_ok=False)
        module.BASE = TARGET
        module.FIXTURE = folder / 'fixture.json'
        if name == 'qso-fields':
            module.CAPTURE = folder / 'qso-capture.json'
            module.RESTART_BASELINE = folder / 'restart-baseline.json'
        if name == 'export':
            module.EXPORT = folder / 'export-files'
        module.CHECKS = []
        module.request = lambda *args, **kwargs: request(*args, **kwargs, base=TARGET)
        completed, error_type = False, None
        try:
            if name == 'card-build':
                export_folder = sorted(path for path in (ROOT / '.dev/m7-01').glob('export-*') if path.is_dir())[-1]
                foreign = json.loads((export_folder / 'fixture.json').read_text(encoding='utf-8'))
                assert foreign['base'] == TARGET and foreign['complete']
                module.smoke(admin, users, {'instanceId': foreign['instanceId'], 'qsoId': foreign['qsos'][0]['qsoId']}, False)
            else:
                module.smoke(admin, {'users': users} if name in ('qso-fields', 'merge-fill') else users)
            completed = True
        except Exception as error:
            error_type = type(error).__name__
            write(folder / 'error.json', {'type': error_type, 'message': str(error),
                  'step': getattr(module, 'STEP', None), 'http': getattr(module, 'LAST_HTTP_FAILURE', None)})
        passed = completed and bool(module.CHECKS) and all(row['passed'] for row in module.CHECKS)
        succeeded = succeeded and passed
        write(ROOT / 'docs/delivery/evidence' / ('m7-01-' + name + '-' + stamp + '.json'),
              {'base': TARGET, 'version': VERSION, 'passed': passed, 'errorType': error_type, 'checks': module.CHECKS})
        print('M701', name, len(module.CHECKS), 'PASS' if passed else 'FAIL', flush=True)
    assert succeeded, 'workflow failed; private details and public result saved'


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--only', choices=['qso-fields', 'merge-fill', 'export', 'card-build'], nargs='+', default=['qso-fields', 'merge-fill', 'export', 'card-build'])
    run(parser.parse_args().only)
