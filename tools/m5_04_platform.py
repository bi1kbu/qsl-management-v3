"""Run the explicitly installed M5-04 halo-test probe on isolated 8091 only."""

from contextlib import redirect_stdout
from datetime import datetime, timezone
import argparse
import io
import json
import sys

from m0_smoke import BASE, ROOT, STATE, request
from m5_03_smoke import write_json


def main():
    sys.stdout.reconfigure(encoding='utf-8')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--result', action='store_true', help='read the last completed report without rerunning writes')
    args = parser.parse_args()
    state = json.loads(STATE.read_text(encoding='utf-8'))
    assert BASE == state['base'] == 'http://127.0.0.1:8091'
    with redirect_stdout(io.StringIO()):
        status, result = request('GET' if args.result else 'POST',
            '/apis/console.api.qslm5receivedlinksprobe.halo.run/v1alpha1/' + ('result' if args.result else 'verify'),
            user=state['admin'])
    stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
    write_json(ROOT / 'docs/delivery/evidence' / f'm5-04-platform-{stamp}.json',
               {'httpStatus': status, 'report': result})
    print('M504 platform HTTP:', status)
    print(json.dumps(result, ensure_ascii=False))
    raise SystemExit(0 if status == 200 and isinstance(result, dict) and result.get('passed') else 1)


if __name__ == '__main__':
    main()
