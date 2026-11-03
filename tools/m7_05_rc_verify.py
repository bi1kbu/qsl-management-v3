"""Compare existing M7-04 native fixtures before/after the approved RC upgrade.

Only reads ordinary APIs. Full observations remain private; published evidence
contains checks and hashes, never credentials or complete business records.
"""

import argparse
from datetime import datetime, timezone
import hashlib
import json
from urllib.parse import urlencode

import m7_04_env as env
from m7_04_task_verify import fixtures

RUN_ID = '20261103t033638z-c6013579'
PRIVATE = env.ROOT / '.dev/m7-05-rc'


def verify(before, after, owner):
    assert before['version'] == '3.0.0-m7.4.2' and before['runId'] == after['runId'] == RUN_ID
    assert after['version'] == '3.0.0-rc.1'
    assert before['startedAt'] != after['startedAt'], 'actual container restart missing'
    assert before['observations'].keys() == after['observations'].keys()
    for key, value in after['observations'].items():
        assert value == before['observations'][key], key + ': changed across RC upgrade'
    old = {row['id']: row for row in before['summary']['items']}
    current = {row['id']: row for row in after['summary']['items']}
    assert all(current.get(key) == row for key, row in old.items()), 'old audit summary changed'
    added = [row for key, row in current.items() if key not in old]
    fixture = fixtures()['import']
    assert len(added) == 1
    assert added[0]['action'] == 'READ_IMPORT_RESULTS' and added[0]['resource'] == 'ImportBatch'
    assert added[0]['objectId'] == fixture['batchId'], 'unexpected new audit event'
    # Reading import results is itself audited; compare the original detail by
    # its identity, not whichever event is now newest.
    first = before['summary']['items'][0]
    query = urlencode({'shardName': first['shardName'], 'entryIndex': first['entryIndex'], 'eventId': first['id']})
    detail = owner.call('GET', env.API + '/instances/' + fixture['callsignId'] + '/audit/detail?' + query)
    assert detail == before['detail']
    assert before['denied'] == after['denied']
    jar = env.ROOT / 'build/libs/qsl-management-3.0.0-rc.1.jar'
    public = {'version': after['version'], 'runId': RUN_ID, 'profile': 'native', 'port': 8095,
              'passed': True, 'actualRestart': True,
              'checkedAt': datetime.now(timezone.utc).isoformat(),
              'jarSha256': hashlib.sha256(jar.read_bytes()).hexdigest(),
              'exactBusinessApiComparisons': len(after['observations']),
              'auditSummaryItemsUnchanged': len(old), 'expectedNewImportReadAudit': len(added),
              'originalAuditDetailUnchanged': True, 'unauthorizedResponses': after['denied'],
              'businessWritesPerformed': False,
              'verificationAdjustment': 'Initial assertion expected an unchanged audit total and compared the newest detail. The import-results read correctly added one audit event. Original observations were retained; verification now checks that event and retrieves the original detail by ID.',
              'scope': 'Upgrade and restart readback of existing fixtures; not a repeat of every historical acceptance scenario.'}
    env.write(env.ROOT / 'docs/delivery/evidence/m7-05-rc-upgrade.json', public)
    print(json.dumps(public, ensure_ascii=False))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('stage', choices=('before', 'after', 'verify'))
    args = parser.parse_args()
    assert env.RUNSET == 'business-revisions'
    profile, pointer, halo = env.active()
    assert profile == 'native' and pointer['runId'] == RUN_ID
    assert pointer['artifactKind'] == 'ordinary'
    version = '3.0.0-m7.4.2' if args.stage == 'before' else '3.0.0-rc.1'
    assert pointer['version'] == version
    jar = env.ROOT / 'build/libs' / ('qsl-management-' + version + '.jar')
    assert hashlib.sha256(jar.read_bytes()).hexdigest() == pointer['artifactSha256']
    PRIVATE.mkdir(exist_ok=True)
    output = PRIVATE / (args.stage + '.json')
    assert not output.exists(), 'preserve existing observations; do not overwrite'
    admin = env.client_for(profile)
    plugin = admin.call('GET', env.PLUGIN)
    assert plugin['spec']['version'] == version and plugin['status']['phase'] == 'STARTED'
    if version == '3.0.0-rc.1':
        assert plugin['spec']['description'] == '按呼号实例管理通联日志、QSL 与眼球卡、库存、寄送、收到实物、审计及备份恢复。'
    credentials = env.read(env.directory(profile) / 'credentials.json')
    owner = env.Client(credentials['owner'], profile)
    if args.stage == 'verify':
        verify(env.read(PRIVATE / 'before.json'), env.read(PRIVATE / 'after.json'), owner)
        return
    template = env.read(env.directory(profile) / 'tasks/resume-repeated-latest.json')
    observations = {}
    for key, row in template['api'].items():
        if key == 'plugin':
            continue
        assert row['path'].startswith(env.API + '/instances/')
        observations[key] = admin.call('GET', row['path'])
    operator = env.Client(credentials['operator'], profile)
    scope = env.API + '/instances/' + fixtures()['import']['callsignId']
    query = urlencode({'from': '2026-11-01', 'to': '2026-11-03', 'page': 1, 'size': 20, 'order': 'DESC'})
    summary = owner.call('GET', scope + '/audit/view?' + query)
    assert summary['complete'] and summary['total'] == len(summary['items']) and summary['items']
    first = summary['items'][0]
    detail_query = urlencode({'shardName': first['shardName'], 'entryIndex': first['entryIndex'], 'eventId': first['id']})
    detail = owner.call('GET', scope + '/audit/detail?' + detail_query)
    assert detail['id'] == first['id'] and len(detail['changes']) == first['changeCount']
    denied = {}
    for label, path in [('qso', scope + '/qsos?page=1&size=20'),
                        ('audit-summary', scope + '/audit/view?' + query),
                        ('audit-detail', scope + '/audit/detail?' + detail_query)]:
        status, _ = operator.raw('GET', path)
        assert status == 403, label + ': expected denied access'
        denied[label] = status
    summary.pop('loadedAt')
    record = {'version': version, 'runId': RUN_ID, 'startedAt': halo['State']['StartedAt'],
              'checkedAt': datetime.now(timezone.utc).isoformat(), 'observations': observations,
              'summary': summary, 'detail': detail, 'denied': denied}
    env.write(output, record)
    if args.stage == 'after':
        verify(env.read(PRIVATE / 'before.json'), record, owner)
    else:
        print(json.dumps({'stage': 'before', 'version': version, 'observations': len(observations),
                          'auditItems': summary['total'], 'permissionsChecked': len(denied)}))


if __name__ == '__main__':
    main()
