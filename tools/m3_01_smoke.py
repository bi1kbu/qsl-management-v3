"""M3-01 controlled HTTP checks, limited to isolated Halo 8091.

Credentials and complete business snapshots stay in ignored .dev. This script
never deploys, restarts, changes native user roles or touches the 8090 environment.
"""
import argparse
from datetime import datetime, timezone
import json
import sys
from urllib.parse import urlencode
import uuid

from m0_smoke import API, BASE, ROOT, STATE, request
from m1_01_smoke import write_json
from m2_05_smoke import legacy_snapshot

FIXTURE = ROOT / '.dev/m3-01-fixture.json'
CAPTURE = ROOT / '.dev/m3-01-upgrade-before.json'
SOURCE = ROOT / '.dev/m2-03-fixture.json'
RESTART_BASELINE = ROOT / '.dev/m3-01-final-before-restart.json'
CHECKS = []


def read(path):
    return json.loads(path.read_text(encoding='utf-8'))


def key():
    return str(uuid.uuid4())


def call(method, path, body=None, user=None, statuses=(200,), label='controlled HTTP'):
    status, result = request(method, path, body, user=user)
    CHECKS.append({'check': label, 'status': status, 'passed': status in statuses})
    assert status in statuses, f'{label}: expected {statuses}, got {status}'
    return result


def check(condition, label):
    CHECKS.append({'check': label, 'passed': bool(condition)})
    assert condition, label
    print('PASS:', label, flush=True)


def preserves(before, after):
    """An upgrade may add fields, but every previously returned fact must match."""
    if isinstance(before, dict):
        return isinstance(after, dict) and all(k in after and preserves(v, after[k]) for k, v in before.items())
    if isinstance(before, list):
        return isinstance(after, list) and len(before) == len(after) and all(preserves(a, b) for a, b in zip(before, after))
    return before == after


def capture(admin, source):
    current = legacy_snapshot(admin)
    if CAPTURE.exists():
        check(preserves(read(CAPTURE), current), 'existing private baseline still matches')
    else:
        write_json(CAPTURE, current)
        check(True, 'pre-upgrade business and original receipt baseline saved privately')


def smoke(admin, source):
    assert not FIXTURE.exists(), 'existing fixture must be inspected rather than overwritten'
    owner, operator = [source['users'][n] for n in ('owner', 'operator')]
    instance = call('POST', API + '/instances', {'requestId': key(), 'callsign': 'BI1M301'}, owner, (201,))
    base = API + '/instances/' + instance['callsignId']
    fixture = {'base': BASE, 'instanceId': instance['callsignId'], 'complete': False}
    write_json(FIXTURE, fixture)
    options = call('GET', API + '/qso-field-options', user=owner)
    check(options['version'] == '3.1.8' and 'SSB' in options['modes'], 'field options reachable by native owner role')
    call('GET', API + '/qso-field-options', statuses=(401, 403), label='anonymous field options denied')
    first = {'requestId': key(), 'qsoDate': '2026-10-22', 'timeOn': '23:59',
             'stationCallsign': 'BI1M301/P', 'call': 'BG4ABC/P', 'mode': 'SSB', 'band': '20m',
             'freq': '14.250000000000001', 'myCity': '北京', 'address': '上海邮寄地址',
             'details': {'timeOff': '00:10', 'rstSent': '59', 'rstRcvd': '57',
                         'srx': '9007199254740993', 'age': '30.5', 'comment': '中文原文',
                         'commentIntl': '独立来源', 'antennaLength': '10.000000000000001', 'freqRx': '145.50000000000001', 'bandRx': '2m'},
             'rig': '测试机', 'rxPwr': '0'}
    path = base + '/qsos'
    qso = call('POST', path, first, owner, (201,), 'create complete QSO')
    fixture.update(qsoId=qso['qsoId'], initial=qso, createCommand=first)
    write_json(FIXTURE, fixture)
    check(qso['rig'] == '测试机' and qso['rxPwr'] == '0', 'single equipment and actual power retained')
    check(qso['details']['srx'] == '9007199254740993' and qso['details'].get('qsoDateOff') is None
          and qso['details']['antennaLength'] == '10.000000000000001',
          'exact numbers and unknown end date survive actual storage')
    check(call('POST', path, first, owner, (201,)) == qso, 'complete create replay is idempotent')
    conflict = {**first, 'requestId': key(), 'band': '40m'}
    call('POST', path, conflict, owner, (400,), 'conflicting frequency requires explicit confirmation')
    confirmed = call('POST', path, {**conflict, 'confirmFrequencyConflict': True}, owner, (201,))
    check(confirmed['freq'] == first['freq'] and confirmed['band'].upper() == '40M', 'confirmed conflict preserves both original facts')
    for invalid in ({'from': '2026-10-23', 'to': '2026-10-22'}, {'from': '2026-02-30'}, {'page': 0}):
        call('GET', path + '?' + urlencode(invalid), user=owner, statuses=(400,), label='invalid query rejected')
    filters = {'from': '0001-01-01', 'to': '9999-12-31', 'mode': 'ssb', 'band': '20m', 'call': 'bg4abc/p', 'page': 1, 'size': 1}
    result = call('GET', path + '?' + urlencode(filters), user=owner)
    check(result['total'] == 1 and result['items'][0]['qsoId'] == qso['qsoId'], 'inclusive arbitrary UTC span combines exact filters before pagination')
    call('GET', path, user=operator, statuses=(403,), label='unshared operator cannot read QSO')
    grant = call('POST', base + '/grants', {'requestId': key(), 'username': operator['name'],
                 'p01': 'READ', 'p02': 'OPERATE', 'p03': 'READ'}, owner, (201,))
    call('GET', path + '/deleted', user=operator, statuses=(403,), label='P02 operate cannot read hidden records')
    call('POST', path + '/' + qso['qsoId'] + '/soft-delete', {'version': qso['version']}, operator,
         (403,), 'P02 operate cannot soft delete')
    candidates = {'rigs': ['IC-705', 'FT-891'], 'antennas': ['EFHW'], 'feedlines': ['RG-58'],
                  'powers': ['5', '20'], 'cities': ['不可自动套用地点', '公园'], 'gridsquares': ['OM89EW']}
    activity = call('POST', base + '/activities', {'requestId': key(), 'name': '分类候选活动',
                    'candidates': candidates}, owner, (201,))
    check(activity['candidates'] == candidates and activity['template'] is None,
          'new activity persists independent category candidates without legacy template')
    legacy_activity = call('POST', base + '/activities', {'requestId': key(), 'name': '旧协议单值候选',
                           'template': {'myCity': '旧地点'}}, owner, (201,))
    check(legacy_activity['candidates']['cities'] == ['旧地点'] and legacy_activity['template'] is None,
          'published single template input is converted to a candidate without losing values')
    call('POST', base + '/activities', {'requestId': key(), 'name': '重复候选',
         'candidates': {**candidates, 'rigs': ['IC-705', 'IC-705']}}, owner, (400,),
         'duplicate category candidates rejected')
    detail_path = path + '/' + qso['qsoId']
    moved = call('POST', detail_path + '/change-activity', {'version': qso['version'], 'activityId': activity['id']}, operator)
    check(moved['activityId'] == activity['id'] and moved['myCity'] == '北京' and moved['rig'] == qso['rig']
          and moved['details'] == qso['details'], 'independent activity move preserves complete facts')
    call('POST', detail_path + '/change-activity', {'version': qso['version'], 'activityId': instance['defaultActivity']['activityId']}, owner,
         (409,), 'stale activity version rejected')
    check(call('POST', path, first, owner, (201,)) == moved, 'original create replay after move returns current record')
    deleted = call('POST', detail_path + '/soft-delete', {'version': moved['version']}, owner)
    call('GET', detail_path, user=operator, statuses=(403,), label='hidden detail denied to operator')
    check(call('GET', path + '/deleted', user=owner)['items'] == [deleted], 'management hidden list retains complete record')
    check(call('GET', path, user=owner)['total'] == 1, 'ordinary list excludes deleted record')
    call('POST', detail_path + '/change-activity', {'version': deleted['version'], 'activityId': activity['id']}, owner,
         (409,), 'deleted QSO cannot change activity')
    fixture.update(complete=True, final=deleted, activity=activity, confirmed=confirmed, grantId=grant['grantId'])
    write_json(FIXTURE, fixture)


def prepare_restart(admin, source):
    report = read(ROOT / '.dev/m3-01-platform.json')
    check(report['passed'], 'platform run completed before final restart')
    snapshot = next(item['evidence'] for item in report['checks']
                    if item['label'] == 'complete-details-independent-card-activity-and-delete')
    base = API + '/instances/' + snapshot['callsignId']
    paths = [base + '/qsos/' + snapshot['qsoId'], base + '/cards/' + snapshot['cardId']]
    write_json(RESTART_BASELINE, {path: call('GET', path, user=admin) for path in paths})
    check(True, 'full-field QSO and independent card captured before ordinary package restart')


def restart(admin, source):
    fixture = read(FIXTURE)
    assert fixture['complete']
    base = API + '/instances/' + fixture['instanceId']
    check(call('GET', base + '/qsos/' + fixture['qsoId'], user=admin) == fixture['final'], 'actual restart preserves deleted QSO and version')
    check(call('GET', base + '/qsos/' + fixture['confirmed']['qsoId'], user=admin) == fixture['confirmed'], 'confirmed conflict remains unchanged after restart')
    check(call('GET', base + '/activities/' + fixture['activity']['id'], user=admin) == fixture['activity'],
          'category candidates persist across actual restart')
    check(preserves(read(CAPTURE), legacy_snapshot(admin)), 'restart retains old business and original receipt result')
    for path, before in read(RESTART_BASELINE).items():
        check(call('GET', path, user=admin) == before, 'full-field platform record unchanged after actual restart')
    call('GET', '/apis/console.api.qslm3qsoprobe.halo.run/v1alpha1/result', user=admin, statuses=(404,), label='ordinary package has no M3 probe')


def main():
    sys.stdout.reconfigure(encoding='utf-8')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=('capture', 'smoke', 'prepare_restart', 'restart'))
    args = parser.parse_args()
    passed = False
    try:
        state, source = read(STATE), read(SOURCE)
        assert state['base'] == source['base'] == BASE == 'http://127.0.0.1:8091'
        globals()[args.mode](state['admin'], source)
        if args.mode == 'smoke':
            check(preserves(read(CAPTURE), legacy_snapshot(state['admin'])), 'upgrade retains existing facts, versions and original receipt result')
        passed = True
    except Exception as error:
        write_json(ROOT / '.dev/m3-01-http-error.json', {'mode': args.mode, 'error': str(error), 'type': type(error).__name__})
        print('FAIL:', args.mode, type(error).__name__, '(details in ignored .dev)', flush=True)
    finally:
        report = {'origin': BASE, 'recordedAt': datetime.now(timezone.utc).isoformat(), 'mode': args.mode,
                  'passed': passed, 'checks': CHECKS}
        write_json(ROOT / f'docs/delivery/evidence/m3-01-http-{args.mode}.json', report)
    if not passed:
        raise SystemExit(1)


if __name__ == '__main__':
    main()
