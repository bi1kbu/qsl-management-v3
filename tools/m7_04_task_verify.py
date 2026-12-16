"""Private ordinary-API/native-archive evidence for M7-04 task restoration.

Importing this module performs no remote calls. Source is always read-only.
All detailed objects and HTTP responses stay below .dev/m7-04.
"""

import argparse
import copy
from datetime import datetime, timezone
import hashlib
from pathlib import Path
import time
import uuid

from m0_smoke import API
import m7_04_env as env
import m7_04_native_backup as native

RAW = '/apis/qsl-management-v3.bi1kbu.com/v1alpha1'
RAW_KINDS = {'importbatches': 'ImportBatch', 'importentries': 'ImportEntry',
             'qsofilltasks': 'QsoFillTask', 'qsofillitems': 'QsoFillItem',
             'cardbuildtasks': 'CardBuildTask', 'cardbuilditems': 'CardBuildItem',
             'qsos': 'Qso', 'cards': 'Card', 'cardbatches': 'CardBatch', 'carddesigns': 'CardDesign'}



def fixtures():
    folder = env.directory('source') / 'tasks'
    reports = {name: env.read(folder / (name + '.json')) for name in ('import', 'fill', 'build')}
    assert all(report['passed'] for report in reports.values()), 'source fixture preparation failed'
    rows = [row['evidence'] for row in reports['import']['checks']]
    return {'import': next(row for row in rows if 'pendingQsoId' in row),
            'merge': next(row for row in rows if 'samples' in row),
            'fill': reports['fill']['checks'][0]['evidence'], 'build': reports['build']}


def build_item_id(task_id, number):
    digest = hashlib.md5((task_id + ':' + str(number)).encode('utf-8')).digest()
    return 'card-build-item-' + str(uuid.UUID(bytes=digest, version=3))


def task_path(kind, fixture):
    route = {'import': 'imports', 'merge': 'imports', 'fill': 'qso-fills', 'build': 'card-builds'}[kind]
    task_id = fixture['batchId' if kind in ('import', 'merge') else 'taskId']
    return API + '/instances/' + fixture['callsignId'] + '/' + route + '/' + task_id


def folder(profile):
    assert profile in env.PROFILES
    result = env.directory(profile) / 'tasks'
    result.mkdir(exist_ok=True)
    return result


def get(snapshot, section, key):
    result = snapshot[section][key]
    assert result['status'] == 200, section + '/' + key + ': HTTP ' + str(result['status'])
    return result['value']


def archive_source(path):
    manifest = env.read(path.parent / 'manifest.json')
    return {'path': str(path.resolve()), 'sha256': native.sha256(path),
            'manifest': manifest, 'versionSource': 'ExtensionStore.version',
            'statusMeaning': 'raw status fields denote archive availability, not HTTP responses'}


def archive_object(objects, symbolic_path):
    assert symbolic_path.startswith(RAW + '/')
    plural, name = symbolic_path[len(RAW) + 1:].split('/')
    return objects.get((RAW_KINDS[plural], name))


def validate_capture(data):
    for key, entry in data['api'].items():
        allowed = (200, 404) if key == 'import.qso.2' else (200,)
        assert entry['status'] in allowed, 'ordinary API snapshot incomplete: ' + key
    for key, entry in data['raw'].items():
        optional = key == 'import.qso.2' or key.startswith('build.item.')
        assert entry['status'] in ((200, 404) if optional else (200,)), 'archive snapshot incomplete: ' + key
    assert data['api']['import.qso.2']['status'] == data['raw']['import.qso.2']['status'], \
        'pending import QSO differs between archive and ordinary API'


def hydrate_source_snapshot(archive_path=None):
    """Offline repair of the preserved source observation; never starts its environment.

    Keep the original denied HTTP responses intact in a separate evidence file.
    API and archive timestamps remain distinct; no claim of simultaneous capture.
    """
    source = folder('source')
    original = source / 'snapshot-latest.json'
    denied = source / 'snapshot-raw403-original.json'
    archive_path = (env.directory('source') / 'native-backups/unfinished-tasks/backup.zip'
                    if archive_path is None else Path(archive_path))
    objects = native.parse_archive(archive_path)
    current = env.read(original)
    assert current['profile'] == 'source', 'wrong source snapshot'
    if not denied.exists():
        assert any(entry['status'] == 403 for entry in current['raw'].values()), 'original denied-read evidence is missing'
        env.write(denied, current)
    else:
        baseline = env.read(denied)
        assert baseline['api'] == current['api'], 'ordinary source API evidence changed'
    data = copy.deepcopy(current)
    data['raw'] = {}
    data['rawArchive'] = archive_source(archive_path)
    data['captureOrder'] = 'existing unfinished-tasks native archive plus later ordinary source API observation; source remained unchanged'
    data['originalDeniedReads'] = str(denied.resolve())
    f = fixtures()

    def add(key, plural, name):
        path = RAW + '/' + plural + '/' + name
        value = archive_object(objects, path)
        data['raw'][key] = {'path': path, 'status': 200 if value is not None else 404,
                            'value': value, 'origin': 'Halo native extensions.data',
                            'statusMeaning': 'archive object availability, not an HTTP response'}
        return value

    for kind, fixture in f.items():
        task_id = fixture['batchId' if kind in ('import', 'merge') else 'taskId']
        plural = {'import': 'importbatches', 'merge': 'importbatches',
                  'fill': 'qsofilltasks', 'build': 'cardbuildtasks'}[kind]
        task = add(kind + '.task', plural, task_id)
        assert task is not None, 'task missing from source native archive'
        if kind == 'import':
            ids = [fixture['qsoId'], fixture['pendingQsoId']]
            for number, key in enumerate(('entryId', 'pendingEntryId'), 1):
                add(kind + '.item.' + str(number), 'importentries', fixture[key])
        elif kind == 'merge':
            ids = [sample['targetId'] for sample in fixture['samples']]
            for sample in fixture['samples']:
                add(kind + '.item.' + str(sample['number']), 'importentries', sample['entryId'])
        elif kind == 'fill':
            ids = [fixture['firstQsoId'], fixture['secondQsoId']]
            for number, key in enumerate(('firstItemId', 'secondItemId'), 1):
                add(kind + '.item.' + str(number), 'qsofillitems', fixture[key])
        else:
            ids = [fixture['qsoId'], fixture['evidence']['secondQsoId'], fixture['evidence']['staleQsoId']]
            add('build.stock', 'cardbatches', fixture['batchId'])
            add('build.originalCard', 'cards', fixture['expectedCardId'])
            add('build.design', 'carddesigns', task['spec']['stock']['design']['cardDesignId'])
            for number in range(1, 4):
                item = add('build.item.' + str(number), 'cardbuilditems', build_item_id(task_id, number))
                if item and item.get('cardId'):
                    add('build.resultCard.' + str(number), 'cards', item['cardId'])
        for number, qso_id in enumerate(ids, 1):
            add(kind + '.qso.' + str(number), 'qsos', qso_id)
    validate_capture(data)
    env.write(source / 'snapshot-archive-hydrated.json', data)
    env.write(original, data)
    print('PASS M704 preserved source snapshot hydrated from native archive; no environment started', flush=True)
    return data


def _capture(profile, reader):
    assert profile in env.PROFILES and env.manifest()['active'] == profile
    f = fixtures()
    archive_label = 'tasks-' + datetime.now(timezone.utc).strftime('%Y%m%dt%H%M%S%fz')
    objects = native.snapshot(profile, archive_label, client=reader)
    archive_path = env.directory(profile) / 'native-snapshots' / archive_label / 'backup.zip'
    data = {'profile': profile, 'capturedAt': datetime.now(timezone.utc).isoformat(),
            'runId': env.pointer(profile)['runId'], 'api': {}, 'raw': {},
            'rawArchive': archive_source(archive_path),
            'captureOrder': 'native archive first, then ordinary API reads; no concurrent QSL mutations'}

    def read(section, key, path):
        if section == 'raw':
            # StorageWriteGuard deliberately denies native QSL routes, including reads.
            # The symbolic path identifies the resource; no request is sent to it.
            value = archive_object(objects, path)
            status = 200 if value is not None else 404
            data[section][key] = {'path': path, 'status': status, 'value': value,
                                 'origin': 'Halo native extensions.data',
                                 'statusMeaning': 'archive object availability, not an HTTP response'}
        else:
            assert not path.startswith(RAW + '/'), 'raw QSL HTTP reads are forbidden'
            status, value = reader.raw('GET', path, timeout=180)
            data[section][key] = {'path': path, 'status': status, 'value': value}
        return value if status == 200 else None

    plugin = read('api', 'plugin', env.PLUGIN)
    assert plugin and plugin.get('status', {}).get('phase') == 'STARTED', 'plugin is not started'
    data['pluginVersion'] = plugin['spec']['version']
    for kind, fixture in f.items():
        prefix = API + '/instances/' + fixture['callsignId']
        path = task_path(kind, fixture)
        read('api', kind + '.task', path)
        read('api', kind + '.items', path + ('/entries' if kind in ('import', 'merge') else '/items')
             + '?page=1&size=100')
        read('api', kind + '.qsos', prefix + '/qsos?page=1&size=100')
        plural = {'import': 'importbatches', 'merge': 'importbatches',
                  'fill': 'qsofilltasks', 'build': 'cardbuildtasks'}[kind]
        task = read('raw', kind + '.task', RAW + '/' + plural + '/' + path.rsplit('/', 1)[1])
        qso_ids = []
        if kind == 'import':
            qso_ids = [fixture['qsoId'], fixture['pendingQsoId']]
            for number, key in enumerate(('entryId', 'pendingEntryId'), 1):
                read('raw', kind + '.item.' + str(number), RAW + '/importentries/' + fixture[key])
        elif kind == 'merge':
            qso_ids = [sample['targetId'] for sample in fixture['samples']]
            for sample in fixture['samples']:
                read('raw', kind + '.item.' + str(sample['number']), RAW + '/importentries/' + sample['entryId'])
                read('api', kind + '.review.' + str(sample['number']),
                     path + '/entries/' + str(sample['number']) + '/review?targetId=' + sample['targetId'])
        elif kind == 'fill':
            qso_ids = [fixture['firstQsoId'], fixture['secondQsoId']]
            for number, key in enumerate(('firstItemId', 'secondItemId'), 1):
                read('raw', kind + '.item.' + str(number), RAW + '/qsofillitems/' + fixture[key])
        else:
            evidence = fixture['evidence']
            qso_ids = [fixture['qsoId'], evidence['secondQsoId'], evidence['staleQsoId']]
            read('api', 'build.stock', prefix + '/cardbatches/' + fixture['batchId'])
            read('raw', 'build.stock', RAW + '/cardbatches/' + fixture['batchId'])
            read('api', 'build.cards', prefix + '/cards?page=1&size=100')
            read('api', 'build.originalCard', prefix + '/cards/' + fixture['expectedCardId'])
            read('raw', 'build.originalCard', RAW + '/cards/' + fixture['expectedCardId'])
            if task:
                design_id = task['spec']['stock']['design']['cardDesignId']
                read('raw', 'build.design', RAW + '/carddesigns/' + design_id)
            for number in range(1, 4):
                item = read('raw', 'build.item.' + str(number),
                            RAW + '/cardbuilditems/' + build_item_id(fixture['taskId'], number))
                if item and item.get('cardId'):
                    read('raw', 'build.resultCard.' + str(number), RAW + '/cards/' + item['cardId'])
                    read('api', 'build.resultCard.' + str(number), prefix + '/cards/' + item['cardId'])
        for number, qso_id in enumerate(qso_ids, 1):
            key = kind + '.qso.' + str(number)
            read('api', key, prefix + '/qsos/' + qso_id)
            raw_qso = read('raw', key, RAW + '/qsos/' + qso_id)
            if raw_qso:
                read('api', key + '.sources', prefix + '/qsos/' + qso_id + '/sources')
    validate_capture(data)
    return data


def snapshot(profile, label='snapshot'):
    assert label.replace('-', '').isalnum(), 'invalid private snapshot label'
    reader = env.client_for(profile)
    data = _capture(profile, reader)
    stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
    path = folder(profile) / (label + '-' + stamp + '.json')
    env.write(path, data)
    env.write(folder(profile) / (label + '-latest.json'), data)
    print('PASS M704 task snapshot:', profile, data['pluginVersion'], flush=True)
    return data

class Checks:
    def __init__(self):
        self.rows = []

    def require(self, condition, label):
        self.rows.append({'check': label, 'passed': bool(condition)})
        assert condition, label


def domain(raw):
    """Compare stored business data while retaining all transport versions separately."""
    return {key: value for key, value in raw.items() if key not in ('apiVersion', 'kind', 'metadata')}


def rows(data, kind):
    result = get(data, 'api', kind + '.items')
    assert result['total'] == len(result['items']), 'task items were truncated'
    return {item['number']: item for item in result['items']}


def receipt(qso, command):
    return [item for item in qso.get('mutationReceipts', []) if item['commandId'] == command]


def assert_initial(data, checks, plugin_target=True):
    f = fixtures()
    source_path = env.directory('source') / 'tasks/snapshot-latest.json'
    assert source_path.is_file(), 'capture the ordinary source before switching profiles'
    source = env.read(source_path)
    for kind in ('import', 'fill', 'build'):
        task = get(data, 'api', kind + '.task')
        original = get(source, 'raw', kind + '.task')
        current = get(data, 'raw', kind + '.task')
        checks.require(task['state'] == 'PAUSED', kind + ': explicit continuation required')
        checks.require(current.get('runner') == original.get('runner')
                       and current.get('runnerIdentity') == original.get('runnerIdentity')
                       and current.get('confirmedAt') == original.get('confirmedAt'),
                       kind + ': original durable execution identity retained')
    protected = ['import.qso.1', 'fill.qso.1', 'fill.qso.2', 'build.qso.1',
                 'build.qso.2', 'build.qso.3', 'build.originalCard']
    protected += ['merge.qso.' + str(number) for number in range(1, 4)]
    for key in protected:
        checks.require(domain(get(data, 'raw', key)) == domain(get(source, 'raw', key)),
                       key + ': restored business object exactly matches source')
    checks.require(data['api']['import.qso.2']['status'] == 404
                   and data['raw']['import.qso.2']['status'] == 404,
                   'import: pending QSO is absent before continuation')
    checks.require(all(row['state'] == 'READY' for row in rows(data, 'import').values()),
                   'import: both receipts remain unfinished')
    checks.require(all(row['state'] == 'READY' for row in rows(data, 'fill').values()),
                   'fill: both receipts remain unfinished')
    checks.require(all(data['raw']['build.item.' + str(number)]['status'] == 404
                       for number in range(1, 4)), 'build: all three result receipts are absent')
    stock = get(data, 'api', 'build.stock')
    checks.require(stock['occupied'] == 1 and stock['available'] == 2,
                   'build: committed original card occupies one unit')
    task = get(data, 'raw', 'build.task')
    plan = {card['number']: card for card in task['spec']['plan']}
    for number in (2, 3):
        expected = plan[number]['qsos'][0]['businessRevision']
        actual = get(data, 'raw', 'build.qso.' + str(number))['businessRevision']
        checks.require(bool(expected) and (expected == actual) == (number == 2),
                       'build: frozen revision distinguishes unchanged and stale QSO ' + str(number))
    for sample in f['merge']['samples']:
        number = sample['number']
        entry = get(data, 'raw', 'merge.item.' + str(number))
        qso = get(data, 'raw', 'merge.qso.' + str(number))
        decision = entry.get('decision')
        checks.require(decision is not None and decision['commandId'] == sample['commandId']
                       and decision['targetRevision'] == sample['frozenTargetRevision'],
                       'merge ' + str(number) + ': frozen command and revision preserved verbatim')
        checks.require(bool(receipt(qso, sample['commandId'])) == sample['committed'],
                       'merge ' + str(number) + ': committed command fact retained')
        if number in (1, 2):
            checks.require((decision['targetRevision'] == qso['businessRevision']) == (number == 1),
                           'merge ' + str(number) + ': freshness independent from Halo numeric version')


def assert_completed(before, after, checks):
    f = fixtures()
    for kind in ('import', 'fill', 'build'):
        task = get(after, 'api', kind + '.task')
        original = get(before, 'raw', kind + '.task')
        current = get(after, 'raw', kind + '.task')
        checks.require(task['state'] == 'COMPLETED', kind + ': task completed')
        checks.require(current.get('runner') == original.get('runner')
                       and current.get('runnerIdentity') == original.get('runnerIdentity'),
                       kind + ': continuation kept original runner identity')
    for key in ('import.qso.1', 'fill.qso.1', 'build.originalCard', 'build.qso.1',
                'build.qso.2', 'build.qso.3', 'merge.qso.2', 'merge.qso.3'):
        checks.require(get(after, 'api', key) == get(before, 'api', key)
                       and get(after, 'raw', key) == get(before, 'raw', key),
                       key + ': exact API and stored object preserved')
    imported = rows(after, 'import')
    checks.require(len(imported) == 2 and all(row['state'] == 'IMPORTED' for row in imported.values())
                   and imported[1]['qsoId'] == f['import']['qsoId']
                   and imported[2]['qsoId'] == f['import']['pendingQsoId'],
                   'import: recovered first receipt and imported untouched second entry')
    original_runner = get(before, 'raw', 'import.task')['runner']
    checks.require(get(after, 'raw', 'import.qso.2')['spec']['createdBy'] == original_runner,
                   'import: new QSO executed by original runner')
    checks.require(get(after, 'api', 'import.qsos')['total'] == 2,
                   'import: no duplicate QSO')
    filled = rows(after, 'fill')
    checks.require(len(filled) == 2 and all(row['state'] == 'APPLIED' for row in filled.values())
                   and all(row['actor'] == get(before, 'raw', 'fill.task')['runner'] for row in filled.values()),
                   'fill: both results belong to original runner')
    checks.require(filled[1]['attemptedAt'] == rows(before, 'fill')[1]['attemptedAt']
                   and get(after, 'api', 'fill.qso.1.sources') == get(before, 'api', 'fill.qso.1.sources'),
                   'fill: first operation timestamp and provenance preserved')
    checks.require(get(after, 'api', 'fill.qso.2')['qth'] == f['fill']['expectedSecondQth']
                   and len(receipt(get(after, 'raw', 'fill.qso.2'), f['fill']['secondItemId'])) == 1,
                   'fill: untouched second QSO filled exactly once')
    built = rows(after, 'build')
    checks.require(len(built) == 3 and built[1]['state'] == 'CREATED'
                   and built[1]['cardId'] == f['build']['expectedCardId']
                   and built[2]['state'] == 'CREATED' and built[3]['state'] == 'SKIPPED'
                   and bool(built[3].get('reason')), 'build: recovered first, created second, skipped stale third')
    stock = get(after, 'api', 'build.stock')
    checks.require(stock['occupied'] == 2 and stock['available'] == 1
                   and get(after, 'api', 'build.cards')['total'] == 2,
                   'build: exactly two physical cards occupy two stock units')
    second_card = get(after, 'raw', 'build.resultCard.2')
    checks.require(second_card['spec']['createdBy'] == get(before, 'raw', 'build.task')['runner']
                   and [row['qsoId'] for row in second_card['spec']['qsoSnapshots']]
                   == [f['build']['evidence']['secondQsoId']],
                   'build: new second card uses original runner and expected snapshot')
    for sample in f['merge']['samples']:
        number = sample['number']
        entry = get(after, 'raw', 'merge.item.' + str(number))
        qso = get(after, 'raw', 'merge.qso.' + str(number))
        checks.require(entry['state'] == sample['expectedStateAfterResume']
                       and get(after, 'api', 'merge.qso.' + str(number))['qth'] == sample['expectedQthAfterResume'],
                       'merge ' + str(number) + ': expected result and current facts retained')
        matches = receipt(qso, sample['commandId'])
        checks.require(len(matches) == (0 if number == 2 else 1),
                       'merge ' + str(number) + ': command applied at most once')
        if number == 2:
            checks.require(entry.get('decision') is None and entry.get('pendingAudit') is None
                           and not rows(after, 'merge')[2]['decisionPending'],
                           'merge 2: stale decision discarded without mutation')
        else:
            original = get(before, 'raw', 'merge.item.' + str(number))['decision']
            checks.require(entry['decision']['commandId'] == original['commandId']
                           and entry['decision']['actor'] == original['actor']
                           and entry['decision']['actorIdentity'] == original['actorIdentity'],
                           'merge ' + str(number) + ': original decision identity retained')
    checks.require(get(after, 'api', 'merge.qsos')['total'] == 3,
                   'merge: continuation created no additional QSO')


def assert_repeated(first, repeated, checks):
    # Exact stored object comparison includes versions, command receipts, provenance and stock.
    for section in ('api', 'raw'):
        for key, original in first[section].items():
            if ('.qso.' in key or key.startswith('build.resultCard.')
                    or key in ('build.stock', 'build.cards', 'build.originalCard')):
                checks.require(repeated[section].get(key) == original,
                               section + '/' + key + ': repeat continuation changed nothing')
    for kind in ('import', 'merge', 'fill', 'build'):
        checks.require(get(first, 'api', kind + '.qsos') == get(repeated, 'api', kind + '.qsos'),
                       kind + ': repeat continuation preserved total business rows')


def _report(profile, action, checks, trace, **extra):
    result = {'profile': profile, 'action': action, 'checks': checks.rows, 'trace': trace, **extra}
    stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
    env.write(folder(profile) / (action + '-' + stamp + '.json'), result)
    env.write(folder(profile) / (action + '-latest.json'), result)
    return result


def verify(profile):
    data = snapshot(profile, 'verify-snapshot')
    checks = Checks()
    passed = False
    try:
        if profile == 'native' and env.RUNSET == 'initial':
            # Historic reproduction remains observation-only.
            checks.require(bool(data['pluginVersion']), 'native package version observed; no plugin-restore assumptions applied')
        elif get(data, 'api', 'import.task')['state'] == 'COMPLETED':
            before_path = folder(profile) / 'resume-before-latest.json'
            assert before_path.is_file(), 'completed checks require this target\'s pre-continuation snapshot'
            assert_completed(env.read(before_path), data, checks)
        else:
            assert_initial(data, checks, plugin_target=profile == 'target')
        passed = True
        return data
    finally:
        _report(profile, 'verify', checks, [], passed=passed, pluginVersion=data['pluginVersion'],
                nativeObservationOnly=profile == 'native' and env.RUNSET == 'initial')
        print(('OBSERVED' if passed and profile == 'native' and env.RUNSET == 'initial' else 'PASS' if passed else 'FAIL') + ' M704 task verification:', profile,
              len(checks.rows), 'checks', flush=True)


def resume(profile, allow_native_resume=False, expected_native_version=None, trigger_admin=False, finish_existing=False):
    assert profile != 'source', 'source task continuation is prohibited'
    assert profile in ('target', 'native')
    if profile == 'native':
        assert allow_native_resume and expected_native_version, 'native continuation requires explicit authorization and observed version'
        previous = env.read(folder(profile) / 'snapshot-latest.json')
        assert previous['pluginVersion'] == expected_native_version, 'inspect native snapshot/version before continuing'
        assert previous['runId'] == env.pointer(profile)['runId'], 'native observation belongs to another environment'
    action = 'finish' if finish_existing else 'resume'
    baseline_path = folder(profile) / 'resume-before-latest.json'
    if finish_existing:
        assert profile == 'target', 'finish applies only to the recorded plugin-restoration target'
        assert baseline_path.is_file(), 'recorded original pre-continuation snapshot required'
        assert (folder(profile) / 'resume-latest.json').is_file(), 'recorded continuation attempt required'
        before = env.read(baseline_path)
        assert before['runId'] == env.pointer(profile)['runId'], 'original continuation belongs to another environment'
    else:
        assert not baseline_path.exists(), 'original continuation baseline exists; use finish to preserve it'
        before = snapshot(profile, 'resume-before')
    if profile == 'native':
        assert before['pluginVersion'] == expected_native_version, 'native version changed since observation'
    checks, trace = Checks(), []
    passed = False
    native = profile == 'native' and env.RUNSET == 'initial'
    admin = env.client_for(profile)
    source_users = env.read(env.directory('source') / 'credentials.json')
    owner = admin if trigger_admin else env.Client(source_users['owner'], profile)
    f = fixtures()

    def post(client, path, body):
        status, value = client.raw('POST', path, body, timeout=180)
        trace.append({'method': 'POST', 'path': path, 'body': body, 'status': status, 'response': value})
        if not native:
            assert status == 200, 'ordinary continuation failed: HTTP ' + str(status)
        return status

    def complete_tasks():
        for kind in ('import', 'fill', 'build'):
            client = admin if kind == 'build' else owner
            path = task_path(kind, f[kind])
            task = client.call('GET', path)
            body = {'version': task['version']}
            if kind == 'build' and task['state'] != 'COMPLETED':
                current = task['currentStock']
                body.update(designVersion=current['design']['version'], batchVersion=current['batch']['version'])
            status = post(client, path + '/continue', body)
            if status != 200:
                continue
            deadline = time.monotonic() + 90
            while True:
                task = client.call('GET', path)
                if task['state'] not in ('RUNNING', 'PREPARING'):
                    break
                assert time.monotonic() < deadline, kind + ' continuation timed out'
                time.sleep(0.3)
            if not native:
                checks.require(task['state'] == 'COMPLETED', kind + ': background continuation completed')

    def complete_merges(observation):
        path = task_path('merge', f['merge'])
        for sample in f['merge']['samples']:
            number = sample['number']
            items = owner.call('GET', path + '/entries?page=1&size=100')
            entry = next(item for item in items['items'] if item['number'] == number)
            # Uncommitted stale revisions are rejected by ordinary execution; committed receipts win.
            post(owner, path + '/entries/' + str(number) + '/continue', {'version': entry['version']})

    try:
        if finish_existing:
            current = snapshot(profile, 'finish-start')
            checks.require(current['runId'] == before['runId'], 'finish: original environment retained')
            for kind in ('import', 'fill', 'build'):
                checks.require(get(current, 'api', kind + '.task')['state'] == 'COMPLETED',
                               kind + ': prior task completion retained before finishing MERGE')
        else:
            if not native:
                assert_initial(before, checks)
            if profile == 'native' and env.RUNSET == 'business-revisions':
                # Reproduce the old numeric collision using ordinary activity changes only.
                sample = f['merge']['samples'][1]
                scope = API + '/instances/' + f['merge']['callsignId']
                qso_path = scope + '/qsos/' + sample['targetId']
                old = owner.call('GET', qso_path)
                checks.require(old['version'] + 2 == sample['frozenTargetVersion'],
                               'native: one activity update can reproduce the exact former version')
                activity_record = folder(profile) / 'collision-activity.json'
                if activity_record.exists():
                    saved_activity = env.read(activity_record)
                    assert saved_activity['runId'] == env.pointer(profile)['runId']
                    assert saved_activity['status'] == 201, 'inspect uncertain activity creation before continuing'
                    activity = saved_activity['value']
                else:
                    request = {'requestId': str(uuid.uuid4()), 'name': 'M704业务修订碰撞验证'}
                    saved_activity = {'runId': env.pointer(profile)['runId'], 'request': request, 'status': None}
                    env.write(activity_record, saved_activity)
                    status, activity = owner.raw('POST', scope + '/activities', request)
                    saved_activity.update(status=status, value=activity)
                    env.write(activity_record, saved_activity)
                    assert status == 201, 'activity creation failed; inspect recorded response'
                trace.append({'method': 'POST', 'path': scope + '/activities', 'status': 201,
                              'activityId': activity['id'], 'record': str(activity_record)})
                status = post(owner, qso_path + '/change-activity',
                              {'version': old['version'], 'activityId': activity['id']})
                assert status == 200
                changed = owner.call('GET', qso_path)
                checks.require(changed['version'] == sample['frozenTargetVersion']
                               and changed['qth'] == old['qth'],
                               'native: Halo numeric version collides while later manual QTH remains')
                before = snapshot(profile, 'resume-before-collision-execution')
                current_revision = get(before, 'raw', 'merge.qso.2')['businessRevision']
                checks.require(current_revision != sample['frozenTargetRevision'],
                               'native: independent revision rejects stale choice despite numeric collision')
                # The timestamped original snapshot remains preserved; this is the actual execution baseline.
                env.write(baseline_path, before)
            complete_tasks()
        complete_merges(current if finish_existing else before)
        after = snapshot(profile, action + '-after')
        if not native:
            assert_completed(before, after, checks)
            complete_tasks()
            complete_merges(after)
            repeated = snapshot(profile, action + '-repeated')
            assert_repeated(after, repeated, checks)
        passed = True
        return after
    finally:
        _report(profile, action, checks, trace, passed=passed, nativeObservationOnly=native,
                originalBaseline=str(baseline_path.resolve()),
                pluginVersion=before['pluginVersion'], trigger='admin' if trigger_admin else 'source-owner')
        print(('OBSERVED' if passed and native else 'PASS' if passed else 'FAIL') + ' M704 task continuation:', profile,
              len(checks.rows), 'checks', flush=True)


def finish(profile, trigger_admin=False):
    """Finish only pending MERGE commands using the preserved first-run baseline.

    The failed resume report and original before snapshot are never overwritten.
    Completed tasks and MERGE results are then explicitly repeated and compared.
    """
    return resume(profile, trigger_admin=trigger_admin, finish_existing=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=('snapshot', 'verify', 'resume', 'finish'))
    parser.add_argument('profile', choices=env.PROFILES)
    parser.add_argument('--allow-native-resume', action='store_true')
    parser.add_argument('--expected-native-version')
    parser.add_argument('--trigger-admin', action='store_true')
    args = parser.parse_args()
    if args.action == 'finish':
        assert not (args.allow_native_resume or args.expected_native_version), 'finish applies only to plugin target'
        finish(args.profile, args.trigger_admin)
    elif args.action == 'resume':
        resume(args.profile, args.allow_native_resume, args.expected_native_version, args.trigger_admin)
    else:
        assert not (args.allow_native_resume or args.expected_native_version or args.trigger_admin), 'continuation flags apply only to resume'
        globals()[args.action](args.profile)


if __name__ == '__main__':
    main()
