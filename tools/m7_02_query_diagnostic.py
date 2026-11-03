"""Bounded read-only HTTP/Performance Schema accounting on the retained ordinary 64-event fixture."""

from datetime import datetime, timezone
import time

from m7_02_env import API, CREDENTIALS, PRIVATE, PROFILE, ROOT, Client, docker, read, target, write
from m7_02_measure import percentile


def snapshot(p):
    query = ("SELECT DIGEST,COUNT_STAR,SUM_TIMER_WAIT,SUM_ROWS_SENT,SUM_ROWS_EXAMINED,DIGEST_TEXT "
             "FROM performance_schema.events_statements_summary_by_digest "
             "WHERE SCHEMA_NAME='halo' AND DIGEST_TEXT LIKE 'SELECT%extensions%' AND DIGEST IS NOT NULL")
    # Use the existing container secret without printing it or changing grants/instrumentation.
    rows = docker('exec', p['databaseContainer'], 'sh', '-c',
                  'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql --user=root --batch --raw '
                  '--skip-column-names --default-character-set=utf8mb4 -e "$1"', 'mysql', query)
    result = {}
    for line in rows.splitlines():
        digest, count, timer, sent, examined, text = line.split('\t', 5)
        result[digest] = {'count': int(count), 'timerPs': int(timer), 'sent': int(sent),
                          'examined': int(examined), 'normalizedSql': text}
    return result


def difference(before, after):
    result = []
    for digest, row in after.items():
        previous = before.get(digest, {'count': 0, 'timerPs': 0, 'sent': 0, 'examined': 0})
        delta = {k: row[k] - previous[k] for k in ('count', 'timerPs', 'sent', 'examined')}
        assert all(value >= 0 for value in delta.values()), 'statistics reset; do not infer deltas'
        if delta['count']:
            result.append({'digest': digest, 'normalizedSql': row['normalizedSql'], **delta})
    return result


def main():
    assert PROFILE == 'mysql-64'
    p, _ = target()
    assert p['runId'] == '20261102t073719z-85728568'
    directory = PRIVATE / 'hotspots-20261102'
    directory.mkdir(exist_ok=True)
    owner = Client(read(CREDENTIALS)['owner'])
    fixture = read(PRIVATE / 'fixture.json')
    base = API + '/instances/' + fixture['main']['callsignId']
    assert owner.call('GET', base + '/qsos?size=1')['total'] == 10300
    today = datetime.now(timezone.utc).date().isoformat()
    output = ROOT / 'docs/delivery/evidence' / ('m7-02-query-diagnostic-' + p['runId'] + '.json')
    assert not output.exists(), 'preserve previous observation'
    report = {'runId': p['runId'], 'at': datetime.now(timezone.utc).isoformat(), 'passed': False,
              'ordinaryPackage': True, 'coldRestart': False, 'cases': [],
              'limits': 'Cumulative database statement elapsed time is not CPU time or full HTTP time; background statements can enter a window.'}
    try:
        cases = [('idle', None), ('qso-page', '/qsos?size=20&page=1'),
                 ('audit-page', '/audit?from=' + today + '&to=' + today + '&resource=Qso&size=20'),
                 ('qso-page-after-audit', '/qsos?size=20&page=1')]
        for label, route in cases:
            before = snapshot(p)
            started = time.monotonic()
            durations = []
            if route is None:
                time.sleep(10)
            else:
                for _ in range(10):
                    status, body, elapsed, _ = owner.raw('GET', base + route)
                    assert status == 200 and body['total'] == 10300
                    durations.append(elapsed)
            elapsed = time.monotonic() - started
            after = snapshot(p)
            write(directory / (label + '-sql.json'), {'before': before, 'after': after})
            report['cases'].append({'case': label, 'seconds': elapsed, 'http': percentile(durations) if durations else None,
                                    'httpSeconds': durations, 'sqlDelta': difference(before, after)})
            write(output, report)
            print('PASS', label, 'HTTP', len(durations), 'SQL selects', sum(r['count'] for r in report['cases'][-1]['sqlDelta']), flush=True)
        report['passed'] = True
    finally:
        write(output, report)


if __name__ == '__main__':
    main()
