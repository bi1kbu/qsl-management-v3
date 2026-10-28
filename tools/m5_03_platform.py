"""Run the explicitly installed M5-03 halo-test probe on isolated 8091 only."""

from contextlib import redirect_stdout
from datetime import datetime, timezone
import io
import json

from m0_smoke import BASE, ROOT, STATE, request
from m5_03_smoke import write_json


state = json.loads(STATE.read_text(encoding='utf-8'))
assert BASE == state['base'] == 'http://127.0.0.1:8091'
with redirect_stdout(io.StringIO()):
    status, result = request('POST', '/apis/console.api.qslm5receivedprobe.halo.run/v1alpha1/verify',
                             user=state['admin'])
stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
write_json(ROOT / 'docs/delivery/evidence' / f'm5-03-platform-{stamp}.json',
           {'httpStatus': status, 'report': result})
print('M503 platform HTTP:', status)
print(json.dumps(result, ensure_ascii=False))
raise SystemExit(0 if status == 200 and result.get('passed') else 1)
