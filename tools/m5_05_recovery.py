"""Bounded M5-05 cold recovery of the fixed 8091 Halo into a fresh 8092 volume.

Preparation: freeze tools/m5_05_smoke.py's dedicated fixture and stop other
business writes. Commands below never deploy a plugin or alter the source
volume in place. Only backup stops/restarts the source, always in finally.

  snapshot --run verified --fixture-run verified
  backup --run verified
  restore --run verified
  verify --run verified
  continue-numbering --run verified

The last command writes only one synthetic physical receipt in the restored
8092 fixture, after successful read-only verification. Credentials, capabilities,
full fixture bodies and archive paths remain in ignored .dev files. Public
evidence contains hashes, counts, lifecycle times and assertion results only.
"""

import argparse
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import re
import socket
import subprocess
import sys
from urllib.parse import urlencode, urlsplit
import urllib.request
import uuid

import m0_recovery as cold
from m0_smoke import API, BASE, ROOT, STATE, request, session


TARGET = 'http://127.0.0.1:8092'
RECOVERY = ROOT / '.dev/recovery/m5-05'
ATTACHMENTS = '/apis/storage.halo.run/v1alpha1/attachments/'
FORMAT = 'qsl-m5-05-cold-recovery-v1'
RESTORE_PREFIX = 'qsl-m5-05-restore-'


def tag(value):
    if not re.fullmatch(r'[a-z0-9][a-z0-9-]{0,47}', value):
        raise ValueError('Run must be a lowercase alphanumeric/hyphen tag of at most 48 characters')
    return value


def paths(run):
    tag(run)
    return {
        'snapshot': ROOT / '.dev' / f'm5-05-{run}-recovery-snapshot.json',
        'pointer': ROOT / '.dev' / f'm5-05-{run}-recovery-run.json',
        'continuation': ROOT / '.dev' / f'm5-05-{run}-number-continuation.json',
    }


def read(path):
    return json.loads(path.read_text(encoding='utf-8'))


def write_new(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open('x', encoding='utf-8', newline='\n') as stream:
        json.dump(value, stream, ensure_ascii=False, indent=2)
        stream.write('\n')


def write_private(path, value):
    with path.open('w', encoding='utf-8', newline='\n') as stream:
        json.dump(value, stream, ensure_ascii=False, indent=2)
        stream.write('\n')


def evidence(run, command, checks, **facts):
    target = ROOT / 'docs/delivery/evidence' / f'm5-05-recovery-{command}-{tag(run)}.json'
    write_new(target, {'run': run, 'command': command, 'at': datetime.now(timezone.utc).isoformat(),
                       'passed': all(row['passed'] for row in checks), 'checks': checks, **facts})


def check(checks, condition, label):
    checks.append({'check': label, 'passed': bool(condition)})
    if not condition:
        raise AssertionError(label)
    print('PASS: ' + label, flush=True)


def private_path(path):
    path = path.resolve()
    if not path.is_relative_to(ROOT.resolve() / '.dev'):
        raise ValueError('Recovery files must remain inside this workspace ignored .dev directory')
    return path


def validate_fixture(value):
    if value['base'] != BASE or BASE != 'http://127.0.0.1:8091' or not value['complete']:
        raise ValueError('Only a completed fixture frozen on the fixed source 8091 is supported')
    scopes = value['scopes']
    if not scopes or len(set(scopes)) != len(scopes):
        raise ValueError('Dedicated source fixture scopes must be nonempty and unique')
    if value['instance']['callsignId'] != scopes[0] or value['instance']['callsign'] != 'BI1M505':
        raise ValueError('Numbering continuation must belong to the dedicated first fixture instance')
    numbering = value['numberingBaseline']
    if (len(numbering['mainFourIds']) != 4 or numbering['retiredMaximumId'] in numbering['mainFourIds']
            or numbering['nextSequence'] != numbering['maximumSequence'] + 1):
        raise ValueError('Restored numbering requires the explicit four-object and retired-maximum fixture baseline')
    prefixes = [API + '/instances/' + scope for scope in scopes]
    for target in value['targets']:
        parsed = urlsplit(target)
        if parsed.scheme or parsed.netloc or not any(parsed.path == prefix or parsed.path.startswith(prefix + '/')
                                                    for prefix in prefixes):
            raise ValueError('Fixture business reads must stay in their original dedicated instances')
    if set(value['snapshot']) != set(value['targets']):
        raise ValueError('Every frozen business target must have exactly one saved response')
    return scopes


def admin():
    state = read(STATE)
    if state['base'] != BASE:
        raise ValueError('Source credentials must belong to the isolated 8091 environment')
    return state['admin']


def get(target, user, base):
    if base not in (BASE, TARGET) or not target.startswith('/') or target.startswith('//'):
        raise ValueError('Only explicit local GET paths on the fixed source/restore pair are supported')
    status, value = request('GET', target, user=user, base=base)
    if status != 200:
        raise RuntimeError('Recovery GET returned HTTP ' + str(status))
    return value


def file_bytes(path, user, base):
    parsed = urlsplit(path)
    if (parsed.scheme or parsed.netloc or parsed.query or parsed.fragment
            or not path.startswith('/upload/') or '..' in parsed.path.split('/')):
        raise ValueError('Only the exact local Halo attachment path can be read from the restore host')
    opener = session(user, base)
    with opener.open(urllib.request.Request(base + path), timeout=30) as response:
        if response.status != 200:
            raise RuntimeError('Local attachment read did not succeed')
        body = response.read()
    return {'path': path, 'bytes': len(body), 'sha256': hashlib.sha256(body).hexdigest()}


def attachment_names(value):
    result = set()
    if isinstance(value, dict):
        if isinstance(value.get('attachmentName'), str):
            result.add(value['attachmentName'])
        for child in value.values():
            result.update(attachment_names(child))
    elif isinstance(value, list):
        for child in value:
            result.update(attachment_names(child))
    return result


def frozen_fixture(value):
    content = value['fixtureText'].encode('utf-8')
    if hashlib.sha256(content).hexdigest() != value['fixtureSha256']:
        raise ValueError('Frozen business fixture bytes differ from their recorded checksum')
    fixture = json.loads(content)
    validate_fixture(fixture)
    return fixture


def business_readback(fixture, run, base, log):
    command = [sys.executable, str(ROOT / 'tools/m5_05_smoke.py'), 'readback', '--run', run,
               '--base', base, '--fixture', str(fixture)]
    result = subprocess.run(command, capture_output=True, encoding='utf-8', check=False, timeout=300)
    write_new(log, {'base': base, 'exitCode': result.returncode, 'stdout': result.stdout, 'stderr': result.stderr})
    if result.returncode:
        raise RuntimeError('Dedicated M5-05 business readback failed; inspect the private readback log')


def snapshot(run, fixture_run):
    work = paths(run)
    if any(path.exists() for path in work.values()):
        raise ValueError('A recovery run already exists; do not replace earlier snapshots or pointers')
    fixture_path = private_path(ROOT / '.dev' / f'm5-05-{tag(fixture_run)}-fixture.json')
    fixture_bytes = fixture_path.read_bytes()
    value = json.loads(fixture_bytes.decode('utf-8'))
    validate_fixture(value)
    checks = []
    # Controlled complete-content GETs can append READ_CONTENT. The business
    # readback preserves original audit events by identity instead of requiring
    # a whole mutable daily document to remain unchanged after these reads.
    business_readback(fixture_path, fixture_run, BASE,
                      ROOT / '.dev' / f'm5-05-{run}-source-readback.json')
    check(checks, fixture_path.read_bytes() == fixture_bytes, 'source frozen fixture remains byte-for-byte unchanged')
    user = admin()
    plugin = get('/apis/plugin.halo.run/v1alpha1/plugins/qsl-management', user, BASE)
    check(checks, plugin['status']['phase'] == 'STARTED', 'source ordinary plugin is started before cold backup')
    references = attachment_names(value['snapshot'])
    check(checks, references and references.issubset(value['attachments']),
          'all current, historical and Card image references have explicit original attachment baselines')
    attachments = {}
    for name, expected in value['attachments'].items():
        record = get(ATTACHMENTS + name, user, BASE)
        content = file_bytes(expected['path'], user, BASE)
        check(checks, content['sha256'] == expected['hash'], 'source attachment original bytes match its frozen fixture')
        attachments[name] = {'record': record, 'content': content}
    captured = {'format': FORMAT, 'run': run, 'fixtureRun': fixture_run, 'source': BASE, 'target': TARGET,
                'capturedAt': datetime.now(timezone.utc).isoformat(), 'pluginVersion': plugin['spec']['version'],
                'fixtureSha256': hashlib.sha256(fixture_bytes).hexdigest(), 'fixtureText': fixture_bytes.decode('utf-8'),
                'attachments': attachments,
                'scope': 'whole-volume file hashes plus controlled complete M5 business, original audit and attachment readback; raw Extension APIs remain forbidden'}
    write_new(work['snapshot'], captured)
    evidence(run, 'snapshot', checks, fixtureSha256=captured['fixtureSha256'],
             snapshotSha256=cold.digest(work['snapshot']), attachmentCount=len(attachments),
             referencedAttachmentCount=len(references), pluginVersion=captured['pluginVersion'])


def source_snapshot(run):
    value = read(private_path(paths(run)['snapshot']))
    if value['format'] != FORMAT or value['run'] != run or value['source'] != BASE or value['target'] != TARGET:
        raise ValueError('Snapshot does not belong to this M5-05 run and fixed host pair')
    frozen_fixture(value)
    return value


def backup(run):
    work = paths(run)
    value = source_snapshot(run)
    fixture_path = private_path(ROOT / '.dev' / f"m5-05-{tag(value['fixtureRun'])}-fixture.json")
    if cold.digest(fixture_path) != value['fixtureSha256']:
        raise ValueError('Source working fixture changed after the recovery snapshot was frozen')
    plugin = get('/apis/plugin.halo.run/v1alpha1/plugins/qsl-management', admin(), BASE)
    if plugin['spec']['version'] != value['pluginVersion'] or plugin['status']['phase'] != 'STARTED':
        raise ValueError('Source plugin changed between snapshot and cold backup')
    if work['pointer'].exists():
        raise ValueError('This run already allocated a backup; earlier backup pointers are immutable to new runs')
    private_path(RECOVERY)
    cold.backup(recovery=RECOVERY, pointer=work['pointer'], snapshot=work['snapshot'],
                run_prefix='m5-05-' + run + '-', verify_source_files=True, ensure_source_ready=True)
    pointer = read(work['pointer'])
    manifest = read(Path(pointer['directory']) / 'manifest.json')
    lifecycle = manifest['sourceLifecycle']
    checks = []
    check(checks, lifecycle['sourceFilesMatchArchive'], 'every archived file matches the independently read stopped source volume')
    check(checks, manifest['stoppedState']['ExitCode'] in (0, 143)
          and not manifest['stoppedState']['Running'] and not manifest['stoppedState']['OOMKilled'],
          'fixed source stopped normally before any data-volume archiving')
    check(checks, lifecycle['sourceReadyAt'], 'source was restarted in finally and became ready before backup returned')
    elapsed = (datetime.fromisoformat(lifecycle['sourceReadyAt'])
               - datetime.fromisoformat(lifecycle['stopRequestedAt'])).total_seconds()
    evidence(run, 'backup', checks, fileCount=len(manifest['files']), archiveBytes=manifest['archiveBytes'],
             archiveSha256=manifest['archiveSha256'], snapshotSha256=manifest['snapshotSha256'],
             sourceLifecycle=lifecycle, stopToReadySeconds=elapsed)


def archived(run, stages):
    work = paths(run)
    pointer = read(private_path(work['pointer']))
    directory = private_path(Path(pointer['directory']))
    if (directory.parent != RECOVERY.resolve() or directory.name != pointer['runId']
            or not pointer['runId'].startswith('m5-05-' + run + '-') or pointer['stage'] not in stages):
        raise ValueError('Recovery pointer is not in the required independent M5-05 run/stage')
    manifest = read(directory / 'manifest.json')
    if (manifest['runId'] != pointer['runId'] or manifest['source']['base'] != BASE
            or manifest['source']['container'] != cold.SOURCE or manifest['source']['volume'] != cold.SOURCE_VOLUME
            or manifest['source']['image'] != cold.IMAGE):
        raise ValueError('Archive manifest and pointer must identify the same fixed source run')
    snapshot_path = directory / 'snapshot.json'
    if cold.digest(snapshot_path) != manifest['snapshotSha256']:
        raise ValueError('Archived snapshot differs from its cold-backup checksum')
    value = read(snapshot_path)
    if value['format'] != FORMAT or value['run'] != run or value['source'] != BASE or value['target'] != TARGET:
        raise ValueError('Archived snapshot belongs to a different run or source/target pair')
    frozen_fixture(value)
    if cold.digest(directory / 'source-files.json') != manifest['sourceFilesSha256']:
        raise ValueError('Independent stopped-source file manifest checksum differs')
    if read(directory / 'source-files.json') != manifest['files']:
        raise ValueError('Independent stopped-source file hashes differ from archive member hashes')
    return pointer, directory, manifest, value


def restore(run):
    pointer, _, _, _ = archived(run, ('backed-up',))
    # Fail before allocating a volume if any listener already occupies 8092.
    with socket.socket() as probe:
        probe.bind(('127.0.0.1', 8092))
    cold.restore(recovery=RECOVERY, pointer_file=paths(run)['pointer'],
                 name_prefix=RESTORE_PREFIX, recovery_label='qsl.m5_05.recovery')
    restored = read(paths(run)['pointer'])
    checks = []
    check(checks, restored['container'] == restored['volume'] == RESTORE_PREFIX + pointer['runId'].lower()
          and restored['volume'] != cold.SOURCE_VOLUME and restored['container'] != cold.SOURCE,
          'restore allocated a separate fresh target container and volume without changing the source volume')
    check(checks, restored['fileHashesMatchBeforeStartup'], 'all restored files match the complete cold archive before Halo starts')
    evidence(run, 'restore', checks, targetBase=TARGET, fileHashesMatchBeforeStartup=True)


def verify(run):
    work = paths(run)
    pointer, directory, _, value = archived(run, ('restored',))
    if pointer['base'] != TARGET or not pointer['fileHashesMatchBeforeStartup']:
        raise ValueError('Business recovery verification requires a fully restored fresh 8092 target')
    if work['continuation'].exists():
        raise ValueError('Original read-only baseline must be verified before target numbering continuation')
    checks = []
    user = admin()
    plugin = get('/apis/plugin.halo.run/v1alpha1/plugins/qsl-management', user, TARGET)
    check(checks, plugin['spec']['version'] == value['pluginVersion'] and plugin['status']['phase'] == 'STARTED',
          'the same ordinary plugin version starts in the restored target')
    for name, expected in value['attachments'].items():
        current = get(ATTACHMENTS + name, user, TARGET)
        check(checks, current == expected['record'], 'original native attachment metadata and stable references restore exactly')
        check(checks, file_bytes(expected['content']['path'], user, TARGET) == expected['content'],
              'original Card, current and historical received-image bytes are read from 8092 and match')
    # Invoke the existing controlled readback against the fixture copied into
    # this backup, never a mutable later source working snapshot.
    fixture_copy = directory / 'business-fixture.json'
    with fixture_copy.open('xb') as stream:
        stream.write(value['fixtureText'].encode('utf-8'))
    check(checks, cold.digest(fixture_copy) == value['fixtureSha256'],
          'business readback consumes the exact immutable fixture bytes copied inside this backup')
    business_readback(fixture_copy, value['fixtureRun'], TARGET,
                      ROOT / '.dev' / f'm5-05-{run}-target-readback.json')
    check(checks, True, 'restored controlled M5 business, relations, original audit and public receipt readback succeeds')
    pointer.update({'stage': 'verified', 'verifiedAt': datetime.now(timezone.utc).isoformat()})
    write_private(work['pointer'], pointer)
    evidence(run, 'verify', checks, pluginVersion=value['pluginVersion'], targetBase=TARGET,
             attachmentCount=len(value['attachments']), rawExtensionReadClaimed=False)


def continuation(run):
    work = paths(run)
    pointer, _, _, value = archived(run, ('verified', 'continued'))
    fixture = frozen_fixture(value)
    scopes = validate_fixture(fixture)
    target = API + '/instances/' + scopes[0] + '/received-items'
    user = admin()
    checks = []
    if not work['continuation'].exists():
        if pointer['stage'] != 'verified':
            raise ValueError('New restored numbering requires completed original read-only verification')
        rows = []
        for deleted in (False, True):
            page = 1
            while True:
                current = get(target + '?' + urlencode({'page': page, 'size': 100, 'deleted': str(deleted).lower()}), user, TARGET)
                rows.extend(current['items'])
                if page * current['size'] >= current['total']:
                    break
                page += 1
        check(checks, rows and all(row['callsignId'] == scopes[0] for row in rows),
              'restored active and hidden sequence records all belong to the exact dedicated fixture instance')
        maximum = max(row['sequence'] for row in rows)
        numbering = fixture['numberingBaseline']
        check(checks, maximum == numbering['maximumSequence']
              and set(numbering['mainFourIds']).issubset({row['id'] for row in rows})
              and any(row['id'] == numbering['retiredMaximumId'] and row['softDeleted']
                      and row['sequence'] == maximum for row in rows),
              'the separate highest-numbered soft-deleted specimen is restored above the four main physical receipts')
        command = {'requestId': str(uuid.uuid4()), 'fields': {'kind': 'OTHER', 'call': None,
                    'receivedDate': datetime.now(timezone.utc).date().isoformat(), 'name': 'M505 restored numbering specimen',
                    'note': 'Created only on the restored 8092 fixture after read-only verification'}, 'images': []}
        write_new(work['continuation'], {'base': TARGET, 'callsignId': scopes[0], 'target': target,
                                         'previousMaximum': maximum, 'command': command, 'complete': False})
    saved = read(work['continuation'])
    if saved['base'] != TARGET or saved['callsignId'] != scopes[0] or saved['target'] != target:
        raise ValueError('Continuation command must stay on its original restored fixture instance')
    status, result = request('POST', target, saved['command'], user=user, base=TARGET)
    check(checks, status == 201, 'restored target accepts the explicit synthetic numbering command')
    check(checks, result['callsignId'] == scopes[0] and result['sequence'] == saved['previousMaximum'] + 1
          and result['number'] == f"R-{result['sequence']:06d}",
          'complete restore continues above the maximum including soft-deleted receipts without reusing their numbers')
    before = get(target + '?size=100', user, TARGET)['total']
    repeated_status, repeated = request('POST', target, saved['command'], user=user, base=TARGET)
    after = get(target + '?size=100', user, TARGET)['total']
    check(checks, repeated_status == 201 and repeated == result and before == after,
          'replaying the same restored command returns the original receipt and creates no extra sequence or record')
    if saved.get('result') is not None:
        check(checks, saved['result'] == result, 'a resumed continuation keeps its previously recorded exact result')
    saved.update({'result': result, 'complete': True})
    write_private(work['continuation'], saved)
    pointer.update({'stage': 'continued', 'continuedAt': datetime.now(timezone.utc).isoformat()})
    write_private(work['pointer'], pointer)
    evidence(run, 'continue-numbering', checks, targetBase=TARGET, previousMaximum=saved['previousMaximum'],
             nextSequence=result['sequence'], replayAddedRecords=after - before)


def main():
    sys.stdout.reconfigure(encoding='utf-8')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('command', choices=('snapshot', 'backup', 'restore', 'verify', 'continue-numbering'))
    parser.add_argument('--run', required=True, type=tag)
    parser.add_argument('--fixture-run', type=tag, help='frozen M5-05 business fixture tag; defaults to --run')
    args = parser.parse_args()
    if args.command == 'snapshot':
        snapshot(args.run, args.fixture_run or args.run)
    else:
        {'backup': backup, 'restore': restore, 'verify': verify, 'continue-numbering': continuation}[args.command](args.run)


if __name__ == '__main__':
    main()
