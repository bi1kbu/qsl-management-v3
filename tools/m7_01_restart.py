"""Actual 8092 restart and ordinary-package continuation of three task types."""

from datetime import datetime, timezone
import time
from urllib.parse import urlencode

from m0_smoke import API, ROOT, request
from m6_05_lifecycle import target
from m6_05_recovery import TARGET, actors, write
from m7_01_platform import VERSION, install, provision


def run():
    target()
    users = provision()
    admin, _ = actors()
    stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')
    folder = ROOT / '.dev/m7-01' / ('restart-' + stamp)
    folder.mkdir(parents=True, exist_ok=False)
    checks, trace, prepared = [], [], {}
    ordinary_restored = False

    def call(method, path, body=None, actor=None, expected=200):
        status, value = request(method, path, body, user=actor or admin, base=TARGET, timeout=300)
        trace.append({'method': method, 'path': path, 'status': status, 'response': value})
        assert status == expected, f'{method} {path}: HTTP {status}, expected {expected}'
        return value

    def check(condition, label):
        checks.append({'check': label, 'passed': bool(condition)})
        assert condition, label
        print('PASS:', label, flush=True)

    def finish_task(path, actor, version):
        call('POST', path + '/continue', {'version': version}, actor)
        deadline = time.monotonic() + 60
        while time.monotonic() < deadline:
            task = call('GET', path, actor=actor)
            if task['state'] != 'RUNNING':
                break
            time.sleep(0.5)
        check(task['state'] == 'COMPLETED', path.split('/')[-2] + ' manual continuation completed')
        return task

    try:
        install(True)
        for name, group, params in [
            ('import', 'qslm3importprobe', {'owner': users['owner']['name'], 'operator': users['operator']['name']}),
            ('fill', 'qslm3fillprobe', {'owner': users['owner']['name']}),
            ('build', 'qslm4buildprobe', {}),
        ]:
            path = f'/apis/console.api.{group}.halo.run/v1alpha1/prepare-restart'
            report = call('POST', path + ('?' + urlencode(params) if params else ''), {})
            write(folder / (name + '-prepare.json'), report)
            check(report.get('passed') is True, name + ' real persisted interrupted fixture prepared')
            prepared[name] = report if name == 'build' else next(
                row['evidence'] for row in report['checks'] if 'callsignId' in row.get('evidence', {}))
        write(folder / 'fixtures.json', prepared)
    finally:
        install(False)
        ordinary_restored = True
        write(folder / 'prepare-http.json', trace)

    completed = False
    try:
        for name, group in [('import', 'qslm3importprobe'), ('fill', 'qslm3fillprobe'), ('build', 'qslm4buildprobe')]:
            status, _ = request('POST', f'/apis/console.api.{group}.halo.run/v1alpha1/prepare-restart', {}, user=admin, base=TARGET)
            check(status in (403, 404), name + ' test endpoint absent in ordinary package')
            f = prepared[name]
            prefix = API + '/instances/' + f['callsignId']
            actor = admin if name == 'build' else users['owner']
            route = {'import': 'imports', 'fill': 'qso-fills', 'build': 'card-builds'}[name]
            path = prefix + '/' + route + '/' + f['batchId' if name == 'import' else 'taskId']
            task = call('GET', path, actor=actor)
            items_path = path + ('/entries' if name == 'import' else '/items') + '?page=1&size=20'
            items = call('GET', items_path, actor=actor)['items']
            check(task['state'] == 'PAUSED' and all(row['state'] == 'READY' for row in items),
                  name + ' actual restart paused without automatic continuation')

            if name == 'import':
                qso_path = prefix + '/qsos/' + f['qsoId']
                before = call('GET', qso_path, actor=actor)
                check(before['version'] == f['expectedQsoVersion'] and before['qth'] == f['expectedQsoQth'],
                      'import committed QSO and later manual edit survived restart')
                finish_task(path, actor, task['version'])
                after = call('GET', qso_path, actor=actor)
                rows = call('GET', items_path, actor=actor)['items']
                check(after == before and len(rows) == 1 and rows[0]['state'] == 'IMPORTED' and rows[0]['qsoId'] == f['qsoId'],
                      'import receipt recovered without rewriting QSO or provenance')
                check(call('GET', prefix + '/qsos?page=1&size=20', actor=actor)['total'] == 1,
                      'import continuation did not create a duplicate QSO')
            elif name == 'fill':
                first_path, second_path = [prefix + '/qsos/' + f[key] for key in ('firstQsoId', 'secondQsoId')]
                before = call('GET', first_path, actor=actor)
                sources = call('GET', first_path + '/sources', actor=actor)
                original = {row['qsoId']: row for row in items}[f['firstQsoId']]
                check(before['version'] == f['expectedFirstVersion'] and before['qth'] == f['expectedFirstQth']
                      and call('GET', second_path, actor=actor).get('qth') is None,
                      'fill committed first edit and untouched second QSO survived restart')
                # An administrator may trigger continuation; execution still belongs to the original runner.
                finish_task(path, admin, task['version'])
                rows = call('GET', items_path, actor=actor)['items']
                check(len(rows) == 2 and all(row['state'] == 'APPLIED' and row['actor'] == task['runner'] for row in rows),
                      'fill recovered old receipt and completed new write under original runner')
                check(next(row for row in rows if row['qsoId'] == f['firstQsoId'])['attemptedAt'] == original['attemptedAt'],
                      'fill committed item retained its original operation time')
                check(call('GET', first_path, actor=actor) == before
                      and call('GET', first_path + '/sources', actor=actor) == sources
                      and call('GET', second_path, actor=actor)['qth'] == f['expectedSecondQth'],
                      'fill continuation preserved manual correction and raw sources while filling remaining QSO')
            else:
                card_path = prefix + '/cards/' + f['expectedCardId']
                batch_path = prefix + '/cardbatches/' + f['batchId']
                before, stock = call('GET', card_path), call('GET', batch_path)
                check(stock['occupied'] == 1 and stock['available'] == stock['initialAvailable'] - 1,
                      'committed physical card already occupies exactly one unit')
                done = finish_task(path, actor, task['version'])
                rows = call('GET', items_path)['items']
                check(len(rows) == 1 and rows[0]['state'] == 'CREATED' and rows[0]['cardId'] == f['expectedCardId']
                      and call('GET', card_path) == before and call('GET', batch_path) == stock,
                      'build receipt recovery preserved original card and inventory')
                call('POST', path + '/continue', {'version': done['version']})
                check(call('GET', prefix + '/cards?page=1&size=20')['total'] == 1,
                      'repeated build continuation did not allocate a second card')
        completed = True
    finally:
        write(folder / 'verify-http.json', trace)
        passed = completed and len(prepared) == 3 and all(row['passed'] for row in checks)
        write(ROOT / 'docs/delivery/evidence' / ('m7-01-restart-' + stamp + '.json'),
              {'base': TARGET, 'version': VERSION, 'ordinaryRestored': ordinary_restored,
               'passed': passed, 'checks': checks})
        print('M701 restart:', len(checks), 'PASS' if passed else 'FAIL', flush=True)


if __name__ == '__main__':
    run()
