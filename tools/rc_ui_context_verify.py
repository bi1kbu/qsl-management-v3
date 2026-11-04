"""Activity-default regression and isolated UI fixtures on the recorded 8095 copy."""
import json
import os
import argparse
import uuid

os.environ['QSL_M704_RUNSET'] = 'business-revisions'
import m7_04_env as env

PRIVATE = env.ROOT / '.dev/rc-ui-context'
FIXTURE = PRIVATE / 'fixture.json'
EVIDENCE = env.ROOT / 'docs/delivery/evidence/rc-ui-context-api.json'


def main(readback=False):
    name, profile, _ = env.active()
    assert name == 'native' and profile['version'] == '3.0.0-rc.3'
    PRIVATE.mkdir(exist_ok=True)
    actor = env.read(env.directory(name) / 'credentials.json')['owner']
    client = env.Client(actor, name)
    if readback:
        fixture = env.read(FIXTURE)
        scope = env.API + '/instances/' + fixture['callsignId']
        default = client.call('GET', scope + '/activities/' + fixture['defaultActivity'])
        other = client.call('GET', scope + '/activities/' + fixture['otherActivity'])
        qso = client.call('GET', scope + '/qsos/' + fixture['qsoId'])
        assert default['defaults']['cities'] == '北京'
        assert other['defaults']['cities'] == '杭州' and other['defaults']['antennas'] is None
        assert qso['myCity'] == '实际地点'
        evidence = env.read(EVIDENCE)
        evidence['restartReadback'] = {'version': profile['version'], 'passed': 3,
                                      'checks': ['sole default', 'explicit and unspecified defaults', 'independent QSO']}
        env.write(EVIDENCE, evidence)
        print('PASS final preview restart readback: 3')
        return
    assert not FIXTURE.exists(), 'preserve the existing UI fixture; do not silently reseed it'
    checks = []

    def check(condition, label):
        assert condition, label
        checks.append(label)

    instance = client.call('POST', env.API + '/instances', {
        'requestId': str(uuid.uuid4()), 'callsign': 'BI1UI',
    }, expected=(201,))
    peer = client.call('POST', env.API + '/instances', {
        'requestId': str(uuid.uuid4()), 'callsign': 'BI1UI',
    }, expected=(201,))
    fixture = {'base': env.BASE, 'callsignId': instance['callsignId'],
               'peerId': peer['callsignId'], 'defaultActivity': instance['defaultActivity']['activityId']}
    env.write(FIXTURE, fixture)
    scope = env.API + '/instances/' + instance['callsignId']
    path = scope + '/activities/' + fixture['defaultActivity']
    default = client.call('GET', path)
    check(all(value is None for value in default['defaults'].values()), 'empty activity has no invented default')
    single = {'name': '默认活动', 'description': '页头与默认值验收样本', 'startsAt': None, 'endsAt': None,
              'callsignSuffix': 'P', 'candidates': {
                  'rigs': ['IC-705'], 'antennas': ['DP'], 'feedlines': ['RG-58'],
                  'powers': ['10'], 'cities': ['北京'], 'gridsquares': ['OM89'],
              }}
    default = client.call('PUT', path, {**single, 'version': default['version']})
    check(default['defaults'] == {key: values[0] for key, values in single['candidates'].items()},
          'sole candidates are effective defaults without explicit selection')
    multi = {'name': '外出活动', 'description': '多候选与覆盖确认验收', 'startsAt': None, 'endsAt': None,
             'callsignSuffix': 'M', 'candidates': {
                 'rigs': ['FT-891', 'IC-7300'], 'antennas': ['垂直天线', '八木天线'],
                 'feedlines': ['RG-213'], 'powers': ['20'], 'cities': ['上海', '杭州'],
                 'gridsquares': ['PM01', 'PL09'],
             }, 'defaults': {'rigs': 'FT-891', 'antennas': None, 'feedlines': None,
                             'powers': None, 'cities': '杭州', 'gridsquares': 'PL09'}}
    activity = client.call('POST', scope + '/activities', {**multi, 'requestId': str(uuid.uuid4())}, expected=(201,))
    fixture['otherActivity'] = activity['id']
    env.write(FIXTURE, fixture)
    check(activity['defaults']['cities'] == '杭州' and activity['defaults']['antennas'] is None,
          'explicit choice applies while unspecified multi-candidate category stays empty')
    bad = {**multi, 'version': activity['version'], 'defaults': {**multi['defaults'], 'cities': '不存在'}}
    check(client.raw('PUT', scope + '/activities/' + activity['id'], bad)[0] == 400,
          'server rejects default outside current candidates')
    check(client.call('GET', scope + '/activities/' + activity['id']) == activity,
          'rejected default does not mutate activity')
    incomplete = {'requestId': str(uuid.uuid4()), 'activityId': fixture['defaultActivity'],
                  'stationCallsign': 'BI1UI/P', 'call': 'BG1UI', 'qsoDate': '2026-11-03',
                  'timeOn': '08:30', 'mode': 'SSB', 'band': '20m', 'qth': '天津'}
    check(client.raw('POST', scope + '/qsos', incomplete)[0] == 400,
          'QSO API does not invent location from activity defaults')
    qso = client.call('POST', scope + '/qsos', {**incomplete, 'requestId': str(uuid.uuid4()),
                                             'myCity': '实际地点'}, expected=(201,))
    fixture['qsoId'] = qso['qsoId']
    before = client.call('GET', scope + '/qsos/' + qso['qsoId'])
    updated = client.call('PUT', scope + '/activities/' + activity['id'],
                         {**multi, 'version': activity['version'],
                          'defaults': {**multi['defaults'], 'cities': '上海'}})
    check(updated['defaults']['cities'] == '上海' and updated['version'] != activity['version'],
          'default-only update persists as a real activity change')
    # Change the activity actually referenced by the historical QSO as well.
    default = client.call('PUT', path, {**single, 'version': default['version'],
                                       'candidates': {**single['candidates'], 'cities': ['天津']}})
    check(client.call('GET', scope + '/qsos/' + qso['qsoId']) == before,
          'activity change does not rewrite existing QSO content or version')
    client.call('PUT', path, {**single, 'version': default['version']})
    # Keep a second distinct city as the interactive overwrite target.
    client.call('PUT', scope + '/activities/' + activity['id'], {**multi, 'version': updated['version']})
    fixture['entryUrl'] = env.EXTERNAL + '/console/qsl-contacts/new?callsignId=' + instance['callsignId']
    env.write(FIXTURE, fixture)
    env.write(EVIDENCE, {'base': env.BASE, 'version': '3.0.0-rc.3', 'checks': checks,
                         'passed': len(checks), 'fixture': fixture})
    print(json.dumps({'passed': len(checks), 'fixture': fixture}, ensure_ascii=False))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--readback', action='store_true')
    main(parser.parse_args().readback)
