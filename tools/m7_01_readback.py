"""Recheck frozen M6-03 facts in the 8092 copy without changing its source fixture."""

from contextlib import redirect_stdout
from datetime import datetime, timezone
import io

import m6_01_smoke
from m0_smoke import ROOT, request
from m6_03_smoke import Fixture
from m6_05_lifecycle import target, wait_plugin
from m6_05_recovery import TARGET, write


def main():
    target()
    wait_plugin(True, '3.0.0-m6.5.0')
    fixture = Fixture('readback', 'm603-verified2')
    fixture.read_base = TARGET
    m6_01_smoke.request = lambda *args, **kwargs: request(*args, **kwargs, base=TARGET)
    passed = False
    error_type = None
    stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')
    try:
        with redirect_stdout(io.StringIO()):
            fixture.readback('3.0.0-m6.5.0')
        passed = bool(fixture.checks) and all(row['passed'] for row in fixture.checks)
        assert passed
    except Exception as error:
        error_type = type(error).__name__
        raise
    finally:
        write(ROOT / '.dev/m7-01' / ('readback-' + stamp + '.json'), {'trace': fixture.trace})
        write(ROOT / 'docs/delivery/evidence' / ('m7-01-readback-' + stamp + '.json'),
              {'base': TARGET, 'version': '3.0.0-m6.5.0', 'passed': passed,
               'errorType': error_type, 'checks': fixture.checks})
        print('M701 restored facts:', len(fixture.checks), 'PASS' if passed else 'FAIL', flush=True)


if __name__ == '__main__':
    main()
