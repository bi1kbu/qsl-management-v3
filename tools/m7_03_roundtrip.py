"""Re-export a completed 8094 restore and compare its archive with the source backup.

Only the QSL backup API is used. Raw archives and detailed differences stay private.
"""
import argparse
from collections import Counter
import copy
import hashlib
import json
import time
import traceback
from pathlib import PurePosixPath
from urllib.parse import urlsplit
from urllib.request import Request
import zipfile

import m7_03_backup_run as run

PRIVATE = run.PRIVATE
PROVENANCE = {'qsl-management/restored-by-job', 'qsl-management/restored-source-sha256',
              'qsl-management/original-created-at'}
# The ordinary readback verifiers deliberately produce these important-read audits.
AUDIT_ACTIONS = {'RESTORE_BACKUP', 'RESTORE_BACKUP_DETACHED', 'DOWNLOAD_BACKUP', 'CREATE_BACKUP',
                 'READ_CONTENT', 'READ_CONTACT', 'READ_IMPORT_ORIGINAL', 'READ_IMPORT_RESULTS'}


def sha(path):
    with path.open('rb') as source:
        return hashlib.file_digest(source, 'sha256').hexdigest()


def checked_json(archive, path, size=None, digest=None):
    assert path and not path.startswith('/') and '..' not in PurePosixPath(path).parts
    info = archive.getinfo(path)
    assert info.file_size <= 16 * 1024 * 1024
    if size is not None:
        assert info.file_size == size
    data = archive.read(info)
    if digest is not None:
        assert hashlib.sha256(data).hexdigest() == digest
    return json.loads(data)


def file_hash(archive, path):
    digest = hashlib.sha256()
    with archive.open(path) as source:
        while chunk := source.read(65536):
            digest.update(chunk)
    return digest.hexdigest()


def diff(expected, actual, path, changes):
    if isinstance(expected, dict) and isinstance(actual, dict):
        for key in sorted(expected.keys() | actual.keys()):
            if key not in expected or key not in actual:
                changes.append(path + '/' + key)
            else:
                diff(expected[key], actual[key], path + '/' + key, changes)
    elif isinstance(expected, list) and isinstance(actual, list):
        if len(expected) != len(actual):
            changes.append(path + '/length')
        for index, (left, right) in enumerate(zip(expected, actual)):
            diff(left, right, path + '/' + str(index), changes)
    elif expected != actual:
        changes.append(path)


def metadata(value):
    value = copy.deepcopy(value)
    meta = value['metadata']
    meta.pop('version', None)
    meta.pop('creationTimestamp', None)
    annotations = meta.get('annotations')
    if annotations is not None:
        for key in PROVENANCE:
            annotations.pop(key, None)
        if not annotations:
            meta.pop('annotations')
    return value


def compare_record(left, right, kind, actor, at, changes, path):
    left, right = metadata(left), metadata(right)
    if kind in ('CallsignInstance', 'CallsignGrant'):
        old, new = left['spec'], right['spec']
        expected_fields = {'updatedBy': actor, 'updatedAt': at}
        if kind == 'CallsignInstance':
            expected_fields.update(ownerAccountCreatedAt=None, grantGeneration=old['grantGeneration'] + 1)
        else:
            expected_fields['active'] = False
        for name, value in expected_fields.items():
            if new.get(name) != value or (name not in new and value is not None):
                changes.append(path + '/spec/' + name)
            old.pop(name, None)
            new.pop(name, None)
    if kind == 'DailyAudit':
        before, after = left['spec'].pop('entries'), right['spec'].pop('entries')
        by_id = {}
        for event in after:
            if event['id'] in by_id:
                changes.append(path + '/duplicate-event/' + event['id'])
            by_id[event['id']] = event
        original = set()
        for event in before:
            event_id = event['id']
            if event_id in original:
                changes.append(path + '/duplicate-source-event/' + event_id)
            original.add(event_id)
            if event_id not in by_id:
                changes.append(path + '/missing-event/' + event_id)
            else:
                diff(event, by_id[event_id], path + '/event/' + event_id, changes)
        for event_id in by_id.keys() - original:
            if by_id[event_id]['action'] not in AUDIT_ACTIONS:
                changes.append(path + '/unexpected-event/' + event_id)
    diff(left, right, path, changes)


def download(client, profile):
    job_path = PRIVATE / ('roundtrip-job-' + profile + '.json')
    target = PRIVATE / ('restored-export-' + profile + '.zip')
    restored_path = PRIVATE / ('restored-' + profile + '.json')
    restored = run.env.read(restored_path)['job']
    assert restored['state'] == 'COMPLETED' and restored['detachAccounts'] is True
    current = client.call('GET', run.env.API + '/backups/' + restored['id'])['job']
    assert current['state'] == 'COMPLETED' and current['actor'] == restored['actor']
    if job_path.exists():
        job = run.env.read(job_path)
        assert job.get('id'), 'export start result unknown; inspect target jobs before retry'
    else:
        run.fixtures.persist(job_path, {'starting': True}, exclusive=True)
        job = client.call('POST', run.env.API + '/backups')
        run.fixtures.persist(job_path, job)
    deadline = time.monotonic() + 600
    while True:
        detail = client.call('GET', run.env.API + '/backups/' + job['id'])
        result = detail['job']
        if result['state'] == 'READY':
            break
        if result['state'] in ('FAILED', 'PAUSED'):
            run.fixtures.persist(PRIVATE / ('roundtrip-error-' + profile + '.json'), detail)
            raise RuntimeError('backup stopped; details saved privately')
        if time.monotonic() >= deadline:
            raise TimeoutError('backup still running; resume with same profile')
        time.sleep(0.5)
    run.fixtures.persist(job_path, result)
    if not target.exists():
        temporary = target.with_suffix('.zip.partial')
        assert not temporary.exists(), 'partial export requires inspection before retry'
        with client.opener.open(Request(run.env.BASE + run.env.API + '/backups/' + job['id'] + '/download'),
                                timeout=300) as response, temporary.open('xb') as out:
            assert response.status == 200
            while chunk := response.read(65536):
                out.write(chunk)
        assert sha(temporary) == result['sha256']
        temporary.rename(target)
    assert sha(target) == result['sha256']
    return target, restored


def compare(source, target, job):
    changes = []
    with zipfile.ZipFile(source) as src, zipfile.ZipFile(target) as dst:
        first, second = checked_json(src, 'manifest.json'), checked_json(dst, 'manifest.json')
        assert first['format'] == second['format']
        def index(items, keys):
            out = {}
            for item in items:
                key = tuple(item[k] for k in keys)
                assert key not in out
                out[key] = item
            return out
        old_records = index(first['records'], ('kind', 'name'))
        new_records = index(second['records'], ('kind', 'name'))
        for kind, name in old_records.keys() - new_records.keys():
            changes.append('missing-record/' + kind + '/' + name)
        for kind, name in new_records.keys() - old_records.keys():
            if kind != 'DailyAudit':
                changes.append('unexpected-record/' + kind + '/' + name)
            else:
                row = new_records[(kind, name)]
                audit = checked_json(dst, row['path'], row['size'], row['sha256'])
                for event in audit['spec']['entries']:
                    if event['action'] not in AUDIT_ACTIONS:
                        changes.append('unexpected-audit/' + name + '/' + event['id'])
        for kind, name in old_records.keys() & new_records.keys():
            a, b = old_records[(kind, name)], new_records[(kind, name)]
            left = checked_json(src, a['path'], a['size'], a['sha256'])
            right = checked_json(dst, b['path'], b['size'], b['sha256'])
            compare_record(left, right, kind, job['actor'], job['createdAt'], changes, kind + '/' + name)
        original_files = index(first['attachments'], ('name',))
        restored_files = index(second['attachments'], ('name',))
        if original_files.keys() != restored_files.keys():
            changes.append('attachment/names')
        for (name,) in original_files.keys() & restored_files.keys():
            a, b = original_files[(name,)], restored_files[(name,)]
            path = 'attachment/' + name
            for key in ('relativePath', 'size', 'sha256', 'missingReason'):
                if a.get(key) != b.get(key):
                    changes.append(path + '/' + key)
            if a.get('filePath'):
                if not b.get('filePath') or file_hash(src, a['filePath']) != a['sha256'] or file_hash(dst, b['filePath']) != a['sha256']:
                    changes.append(path + '/bytes')
            if a.get('metadataPath'):
                left = checked_json(src, a['metadataPath'], digest=a.get('metadataSha256'))
                right = checked_json(dst, b['metadataPath'], digest=b.get('metadataSha256'))
                lspec, rspec = left['spec'], right['spec']
                for field, expected in [('ownerName', job['actor']), ('policyName', 'default-policy'), ('groupName', None)]:
                    if rspec.get(field) != expected:
                        changes.append(path + '/spec/' + field)
                    lspec.pop(field, None)
                    rspec.pop(field, None)
                diff(lspec, rspec, path + '/spec', changes)
                la = left['metadata'].get('annotations', {})
                ra = right['metadata'].get('annotations', {})
                for key in ('storage.halo.run/local-relative-path', 'storage.halo.run/uri'):
                    if la.get(key) != ra.get(key):
                        changes.append(path + '/metadata/annotations/' + key)
                lp = (left.get('status') or {}).get('permalink')
                rp = (right.get('status') or {}).get('permalink')
                if lp is not None and (rp is None or urlsplit(lp).path != urlsplit(rp).path):
                    changes.append(path + '/permalink-raw-path')
        counts = Counter(kind for kind, _ in old_records)
        return changes, counts, len(original_files)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--profile', required=True, choices=('target', 'h2'))
    profile = parser.parse_args().profile
    client = run.fixtures.client_for(profile)
    try:
        target, job = download(client, profile)
        changes, counts, files = compare(run.ZIP, target, job)
    except Exception:
        (PRIVATE / ('roundtrip-error-' + profile + '.txt')).write_text(
            traceback.format_exc(), encoding='utf-8', newline='\n')
        print(json.dumps({'passed': False, 'errors': 1}))
        raise SystemExit(1) from None
    report = {'differences': sorted(changes), 'counts': dict(counts), 'attachments': files}
    run.fixtures.persist(PRIVATE / ('roundtrip-differences-' + profile + '.json'), report)
    print(json.dumps({'passed': not changes, 'records': sum(counts.values()), 'kinds': len(counts),
                      'attachments': files, 'differences': len(changes),
                      'sourceSha256': sha(run.ZIP), 'exportSha256': sha(target)}))
    if changes:
        raise SystemExit(1)


if __name__ == '__main__':
    main()
