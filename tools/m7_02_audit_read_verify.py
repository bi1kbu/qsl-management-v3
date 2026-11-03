"""Compare audit reads on an isolated cold copy of the completed 64-event workload."""

import argparse
from datetime import datetime, timezone
import hashlib
import json
import os
import secrets
import zipfile
from urllib.parse import urlencode

assert os.environ.get('QSL_M702_PROFILE') == 'mysql-read'
import m7_02_env as env
from m7_02_env import API, CONSOLE, CREDENTIALS, POINTER, PRIVATE, ROOT, Client, docker, health, read, ready, target, write
from m7_02_hotspot_probe import clone
from m7_02_measure import percentile
from m7_02_mysql import sql, database_ready, resource_snapshot
from m7_02_query_diagnostic import snapshot, difference

VERSION = '3.0.0-m7.2.3'


def data_hash(p):
    rows = sql(p, "SELECT name,SHA2(data,256) FROM extensions WHERE name LIKE '%/dailyaudits/%' OR name LIKE '%/qsos/%' ORDER BY name")
    return hashlib.sha256(rows.encode('utf-8')).hexdigest()


def measure(owner, p, path, expected, label):
    before = snapshot(p)
    resources_before = resource_snapshot(p['container'])
    values, sizes = [], []
    for _ in range(20):
        status, value, elapsed, size = owner.raw('GET', path)
        assert status == 200 and value['total'] == expected
        values.append(elapsed)
        sizes.append(size)
    resources_after = resource_snapshot(p['container'])
    result = {'label': label, 'http': percentile(values), 'httpSeconds': values,
              'responseBytes': sizes, 'sqlDelta': difference(before, snapshot(p)),
              'resourcesBefore': resources_before, 'resourcesAfter': resources_after}
    write(PRIVATE / (label + '.json'), result)
    print('PASS', label, result['http'], 'SELECTs', sum(r['count'] for r in result['sqlDelta']), flush=True)
    return result


def baseline():
    env.VERSION = '3.0.0-m7.2.1'
    clone()
    p, _ = target()
    fixture = read(PRIVATE / 'fixture.json')
    owner = Client(read(CREDENTIALS)['owner'])
    base = API + '/instances/' + fixture['main']['callsignId'] + '/audit'
    today = datetime.now(timezone.utc).date().isoformat()
    filters = {'from': today, 'to': today, 'resource': 'Qso', 'page': 1, 'size': 20}
    cases = []
    for patch in ({}, {'page': 2}, {'page': 516}, {'page': 999}, {'actor': 'missing-operator'}, {'action': 'UPDATE'},
                  {'from': '1900-01-01', 'to': '9999-12-31'}):
        query = {**filters, **patch}
        cases.append({'query': query, 'body': owner.call('GET', base + '?' + urlencode(query))})
    write(PRIVATE / 'baseline-cases.json', cases)
    assert cases[0]['body']['total'] == 10300
    write(PRIVATE / 'baseline-data.json', {'dataSha256': data_hash(p), 'base': base, 'filters': filters})
    measure(owner, p, base + '?' + urlencode(filters), 10300, 'baseline-full')
    p['stage'] = 'read-baseline'
    write(POINTER, p)


def candidate():
    p, _ = target()
    assert p['stage'] in ('read-baseline', 'read-candidate')
    jar = ROOT / 'build/libs' / ('qsl-management-' + VERSION + '.jar')
    with zipfile.ZipFile(jar) as archive:
        assert not any('ProbeEndpoint' in n or 'M7TimedQsoOperations' in n for n in archive.namelist())
    raw = jar.read_bytes()
    assert p.get('artifactSha256') != hashlib.sha256(raw).hexdigest(), 'already installed; retain this observation'
    boundary = 'audit-read-' + secrets.token_hex(16)
    body = (f'--{boundary}\r\nContent-Disposition: form-data; name="source"\r\n\r\nFILE\r\n'
            f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{jar.name}"\r\n'
            'Content-Type: application/java-archive\r\n\r\n').encode('utf-8') + raw + f'\r\n--{boundary}--\r\n'.encode('ascii')
    admin = Client(read(CREDENTIALS)['admin'])
    admin.call('POST', CONSOLE + '/plugins/qsl-management/upgrade', body, expected=(200, 201),
               media='multipart/form-data; boundary=' + boundary)
    docker('stop', '-t', '60', p['container'])
    docker('restart', '-t', '60', p['databaseContainer'])
    database_ready(p)
    docker('start', p['container'])
    health()
    ready(Client(read(CREDENTIALS)['admin']))
    p.update(stage='read-candidate', artifactSha256=hashlib.sha256(raw).hexdigest())
    write(POINTER, p)


def verify():
    p, _ = target()
    assert p['stage'] == 'read-candidate'
    before = read(PRIVATE / 'baseline-data.json')
    base, filters = before['base'], before['filters']
    owner = Client(read(CREDENTIALS)['owner'])
    reader = Client(read(CREDENTIALS)['reader'])
    assert data_hash(p) == before['dataSha256'], 'existing QSO/audit content changed'
    report = {'runId': p['runId'], 'version': VERSION, 'passed': False, 'checks': {}, 'measurements': []}
    output = ROOT / 'docs/delivery/evidence' / ('m7-02-audit-read-' + p['runId'] + '-hybrid.json')
    assert not output.exists(), 'preserve previous observation'
    try:
        # Preserve the first queries after restart in the result, including cold-start variation.
        report['measurements'].append(measure(owner, p, base + '?' + urlencode(filters), 10300, 'hybrid-full'))
        for case in read(PRIVATE / 'baseline-cases.json'):
            query, old = case['query'], case['body']
            assert owner.call('GET', base + '?' + urlencode(query)) == old
            summary = owner.call('GET', base + '/view?' + urlencode(query))
            assert summary['complete'] is False and summary['order'] == 'DESC'
            assert summary['total'] == old['total'] and len(summary['items']) == len(old['items'])
            for item, event in zip(summary['items'], old['items']):
                assert 'changes' not in item and item['changeCount'] == len(event['changes'])
                assert all(item.get(k) == v for k, v in event.items() if k != 'changes')
                locator = {'shardName': item['shardName'], 'entryIndex': item['entryIndex'], 'eventId': item['id']}
                assert owner.call('GET', base + '/detail?' + urlencode(locator)) == event
        report['checks']['sevenFilterPagesSameAsBaselineAndAllSelectedDetailsMatch'] = True
        first_page = read(PRIVATE / 'baseline-cases.json')[0]['body']
        event = first_page['items'][0]
        fixed = {**filters, 'fixedResource': event['resource'], 'fixedObjectId': event['objectId']}
        expected = owner.call('GET', base + '?' + urlencode({**filters, 'objectId': event['objectId']}))
        complete = owner.call('GET', base + '/view?' + urlencode(fixed))
        assert complete['complete'] is True and complete['total'] == expected['total']
        assert [i['id'] for i in complete['items']] == [i['id'] for i in expected['items']]
        assert len(complete['items']) <= 2000 and len(json.dumps(complete['items'], ensure_ascii=False, separators=(',', ':')).encode('utf-8')) <= 1024 * 1024
        asc = owner.call('GET', base + '/view?' + urlencode({**fixed, 'order': 'ASC'}))
        assert [i['id'] for i in asc['items']] == [i['id'] for i in reversed(complete['items'])]
        no_match = owner.call('GET', base + '/view?' + urlencode({**fixed, 'actor': 'missing-operator'}))
        assert no_match['complete'] is True and no_match['total'] == 0 and no_match['items'] == complete['items']
        small_base = API + '/instances/' + read(PRIVATE / 'fixture.json')['other']['callsignId'] + '/audit'
        small_query = {'from': filters['from'], 'to': filters['to'], 'size': 100}
        small_old = owner.call('GET', small_base + '?' + urlencode(small_query))
        small = owner.call('GET', small_base + '/view?' + urlencode(small_query))
        assert small['complete'] is True and 0 < small['total'] < 100
        assert [i['id'] for i in small['items']] == [i['id'] for i in small_old['items']]
        small_asc = owner.call('GET', small_base + '/view?' + urlencode({**small_query, 'order': 'ASC'}))
        assert [i['id'] for i in small_asc['items']] == [i['id'] for i in reversed(small['items'])]
        # Large ranges retain server paging in either append order, including the tail page.
        large_asc = owner.call('GET', base + '/view?' + urlencode({**filters, 'order': 'ASC'}))
        tail = owner.call('GET', base + '?'+ urlencode({**filters, 'size': 100, 'page': 103}))
        assert large_asc['complete'] is False and large_asc['total'] == 10300
        assert [i['id'] for i in large_asc['items']] == [i['id'] for i in reversed(tail['items'])][:20]
        report['checks']['completeSmallScopesAndExactLargePagesBothAppendOrders'] = True
        first = owner.call('GET', base + '/view?' + urlencode(filters))['items'][0]
        locator = {'shardName': first['shardName'], 'entryIndex': first['entryIndex'], 'eventId': first['id']}
        assert reader.raw('GET', base + '/view?' + urlencode(filters))[0] == 403
        assert reader.raw('GET', base + '/detail?' + urlencode(locator))[0] == 403
        assert owner.raw('GET', API + '/audit/view?' + urlencode(filters))[0] == 403
        assert owner.raw('GET', API + '/audit/detail?' + urlencode(locator))[0] == 403
        foreign = API + '/instances/' + read(PRIVATE / 'fixture.json')['other']['callsignId'] + '/audit/detail?'
        assert owner.raw('GET', foreign + urlencode(locator))[0] == 404
        assert owner.raw('GET', base + '/detail?' + urlencode({**locator, 'eventId': 'wrong-event'}))[0] == 404
        report['checks']['nativeRolesAndServiceScopeProtectSummariesAndDetails'] = True
        report['measurements'].append(measure(owner, p, base + '/view?' + urlencode(filters), 10300, 'hybrid-summary'))
        report['smallScope'] = {'entries': small['total'], 'summaryBytes': len(json.dumps(small, ensure_ascii=False, separators=(',', ':')).encode('utf-8')),
                                'complete': small['complete']}
        report['baseline'] = read(PRIVATE / 'baseline-full.json')
        report['checks']['ordinaryProbeAbsent'] = Client(read(CREDENTIALS)['admin']).raw('GET', '/apis/console.api.qslm702cpu.halo.run/v1alpha1/result')[0] == 404
        report['checks']['allExistingQsoAndAuditHashesUnchanged'] = data_hash(p) == before['dataSha256']
        assert all(report['checks'].values())
        report['passed'] = True
        report['artifactSha256'] = p['artifactSha256']
        print('PASS real Halo audit read comparison and scope checks', flush=True)
    finally:
        write(output, report)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=['baseline', 'candidate', 'verify'])
    {'baseline': baseline, 'candidate': candidate, 'verify': verify}[parser.parse_args().mode]()
