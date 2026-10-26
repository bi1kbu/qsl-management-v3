"""8091-only real recovery probe. Prepare with halo-test, verify after ordinary-JAR restart."""
import argparse
import json
import time
from m0_smoke import API, BASE, ROOT, STATE, request
from m1_01_smoke import write_json

FIXTURE = ROOT / '.dev/m4-02-recovery.json'
PROBE = '/apis/console.api.qslm4buildprobe.halo.run/v1alpha1'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=['prepare', 'verify'])
    args = parser.parse_args()
    state = json.loads(STATE.read_text(encoding='utf-8'))
    assert state['base'] == BASE == 'http://127.0.0.1:8091'
    checks = []

    def call(method, target, body=None, expected=200):
        status, value = request(method, target, body, user=state['admin'])
        assert status == expected, (method, target, status)
        return value

    def check(condition, label):
        checks.append({'check': label, 'passed': bool(condition)})
        assert condition, label
        print('PASS:', label, flush=True)

    if args.mode == 'prepare':
        assert not FIXTURE.exists(), 'do not replace an existing recovery fixture'
        result = call('POST', PROBE + '/prepare-restart', {})
        check(result['passed'], 'real Card write succeeded while receipt write was interrupted')
        write_json(FIXTURE, result)
        write_json(ROOT / 'docs/delivery/evidence/m4-02-platform-recovery-prepare.json', result)
        return

    fixture = json.loads(FIXTURE.read_text(encoding='utf-8'))
    prefix = API + '/instances/' + fixture['callsignId']
    target = prefix + '/card-builds/' + fixture['taskId']
    # Caller must deploy the ordinary JAR and restart first. No test endpoint survives.
    call('GET', PROBE + '/restart-result', expected=404)
    task = call('GET', target)
    items = call('GET', target + '/items')['items']
    stock = call('GET', prefix + '/cardbatches/' + fixture['batchId'])
    check(task['state'] == 'PAUSED' and items[0]['state'] == 'READY',
          'ordinary process leaves interrupted task paused and does not resume automatically')
    check(stock['occupied'] == 1 and stock['available'] == stock['initialAvailable'] - 1,
          'saved card occupies exactly one unit before recovering its receipt')
    before = call('GET', prefix + '/cards/' + fixture['expectedCardId'])
    call('POST', target + '/continue', {'version': task['version'],
                                      'designVersion': None, 'batchVersion': None})
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        task = call('GET', target)
        if task['state'] != 'RUNNING':
            break
        time.sleep(0.2)
    check(task['state'] == 'COMPLETED', 'manual continuation completes receipt recovery')
    items = call('GET', target + '/items')['items']
    check(items[0]['state'] == 'CREATED' and items[0]['cardId'] == fixture['expectedCardId'],
          'recovered receipt points to the original deterministic card')
    after = call('GET', prefix + '/cards/' + fixture['expectedCardId'])
    stock_after = call('GET', prefix + '/cardbatches/' + fixture['batchId'])
    check(before == after and stock_after == stock,
          'recovery neither rewrites the card nor consumes inventory again')
    call('POST', target + '/continue', {'version': task['version']})
    check(call('GET', prefix + '/cards?page=1&size=20')['total'] == 1,
          'repeated continuation keeps exactly one physical card')
    write_json(ROOT / 'docs/delivery/evidence/m4-02-platform-recovery-readback.json',
               {'target': 'isolated Halo 8091', 'passed': True, 'checks': checks})


if __name__ == '__main__':
    main()
