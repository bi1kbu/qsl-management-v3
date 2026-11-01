"""Run the current M6-03 business flow on fresh, pointer-bound 8092 objects.

Reuses the already-maintained workflow assertions, with its HTTP adapter pinned
to the copy and all fixture/credential/evidence paths owned by M7-01.
"""

from datetime import datetime, timezone
import argparse
import json
from pathlib import Path
import secrets

import m6_01_smoke
from m0_smoke import ROOT, request
from m6_03_smoke import Fixture as ExistingFixture, smoke
from m6_05_lifecycle import target, wait_plugin
from m6_05_recovery import TARGET, actors, write
from m7_01_platform import VERSION


class Fixture(ExistingFixture):
    def __init__(self, previous=None, label="parcel-flow"):
        target()
        self.label = label
        self.mode, self.read_base = ('readback' if previous else 'smoke'), TARGET
        self.run = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ').lower()
        folder = Path(previous).resolve() if previous else ROOT / '.dev/m7-01' / (label + '-' + self.run)
        assert folder.parent == (ROOT / '.dev/m7-01').resolve()
        if not previous:
            folder.mkdir(parents=True, exist_ok=False)
        self.file, self.credentials_file = folder / 'fixture.json', folder / 'credentials.json'
        self.checks, self.trace, self.step = [], [], 'fresh M701 current parcel flow'
        self.admin, _ = actors()
        self.owner = json.loads((ROOT / '.dev/m7-01/platform-users.json').read_text(encoding='utf-8'))['owner']
        if previous:
            self.operator = json.loads(self.credentials_file.read_text(encoding='utf-8'))['operator']
            self.saved = json.loads(self.file.read_text(encoding='utf-8'))
            assert self.saved['base'] == TARGET and self.saved['complete']
            self.original_bytes = self.file.read_bytes()
            m6_01_smoke.request = lambda *args, **kwargs: request(*args, **kwargs, base=TARGET)
            return
        self.operator = {'name': 'm701-parcel-op-' + secrets.token_hex(6), 'password': 'M701!' + secrets.token_hex(16)}
        write(self.credentials_file, {'base': TARGET, 'operator': self.operator})
        self.saved = {'base': TARGET, 'complete': False, 'scopes': [], 'instances': [], 'resources': {},
                      'targets': [], 'rawTargets': [], 'attachments': {}, 'auditScopes': {}, 'publicReceipts': [],
                      'siteParcels': [], 'bureauIds': [], 'operatorName': self.operator['name'],
                      'auditDates': [datetime.now(timezone.utc).date().isoformat()]}
        self.save()
        self.original_bytes = self.file.read_bytes()
        m6_01_smoke.request = lambda *args, **kwargs: request(*args, **kwargs, base=TARGET)

    def finish(self, passed, error=None):
        if error:
            self.checks.append({'check': self.step, 'passed': False, 'errorType': type(error).__name__})
        name = 'parcel-readback' if self.mode == 'readback' else self.label
        write(self.file.parent / (name + '-' + self.run + '-http.json'), {'trace': self.trace, 'error': str(error) if error else None})
        write(ROOT / 'docs/delivery/evidence' / ('m7-01-' + name + '-' + self.run + '.json'),
              {'base': TARGET, 'version': VERSION, 'passed': passed, 'checks': self.checks})
        print('M701 current parcel flow:', len(self.checks), 'PASS' if passed else 'FAIL', flush=True)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--readback-fixture', help='existing private M701 parcel-flow folder')
    parser.add_argument('--routes', action='store_true', help='run direct/Bureau, mixed-parcel and blocking boundaries')
    args = parser.parse_args()
    assert not (args.readback_fixture and args.routes)
    wait_plugin(True, VERSION)
    fixture = Fixture(args.readback_fixture, label='routes' if args.routes else 'parcel-flow')
    try:
        if args.readback_fixture:
            fixture.readback(VERSION)
        elif args.routes:
            m6_01_smoke.smoke(fixture, VERSION)
        else:
            smoke(fixture, VERSION)
        passed = bool(fixture.checks) and all(row['passed'] for row in fixture.checks)
    except Exception as error:
        fixture.finish(False, error)
        raise
    fixture.finish(passed)
    assert passed
