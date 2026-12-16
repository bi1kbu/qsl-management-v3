"""Read-only, 8097-only evidence checks immediately before/after the approved V2 migration.

No HTTP client, credentials file, mutation API or source-object JSON is exposed. SQL reads use
the existing guarded container connection. Private output contains fingerprints/identities and
derived totals only; stdout contains counts, booleans and fixed issue codes. Run baseline before
confirmation, then verify and files after COMPLETED and before normal business edits. Use distinct
labels after completion and after a later restart; evidence files are never overwritten.
"""
import argparse
import base64
from collections import Counter, defaultdict
import copy
import hashlib
import json
import re
import struct
import uuid
import zipfile
import yaml

import fut07_migration_live as live
import fut07_native_restore as native

NEW_PREFIX = '/registry/qsl-management-v3.bi1kbu.com/'
NOTICE_PREFIX = '/registry/notification.halo.run/'
CONTROL_KINDS = {'V2MigrationJob', 'V2MigrationItem', 'V2MigrationSourceRecord'}
TARGET_COUNTS = {'CallsignInstance': 1, 'Activity': 1, 'SharedProfile': 200, 'Bureau': 4,
                 'EquipmentModel': 21, 'CardDesign': 8, 'CardDesignOrder': 1, 'Qso': 315,
                 'Card': 374, 'ReceivedItem': 280, 'CardApplication': 43}
BASELINE = live.PRIVATE / 'migration-readonly-baseline.json'
BEFORE_UPGRADE = live.ROOT / '.dev/fut07-restore/before-v3-upgrade-20261115.json'


def snapshot():
    pointer, halo = native.guarded(live.RUN)
    value = "CAST(data AS CHAR CHARACTER SET utf8mb4)"
    # Both namespaces and the manifest are observed in one read-only database transaction.
    sql = ("SET SESSION TRANSACTION READ ONLY; START TRANSACTION WITH CONSISTENT SNAPSHOT; "
           "SELECT 'F', name, SHA2(data,256), version FROM extensions WHERE name LIKE '"
           + native.PREFIX + "%' OR name LIKE '" + NOTICE_PREFIX + "%' ORDER BY name; "
           "SELECT 'N', name, HEX(data), version FROM extensions WHERE name LIKE '" + NOTICE_PREFIX + "%' ORDER BY name; "
           "SELECT 'D', name, HEX(data), version FROM extensions WHERE name LIKE '" + NEW_PREFIX
           + "%' AND JSON_UNQUOTE(JSON_EXTRACT(" + value + ", '$.kind')) <> 'V2MigrationSourceRecord' ORDER BY name; "
           "SELECT 'S', name, SHA2(data,256), version, "
           "HEX(JSON_UNQUOTE(JSON_EXTRACT(" + value + ", '$.spec.taskId'))), "
           "JSON_EXTRACT(" + value + ", '$.spec.ordinal') FROM extensions WHERE name LIKE '" + NEW_PREFIX
           + "%' AND JSON_UNQUOTE(JSON_EXTRACT(" + value + ", '$.kind')) = 'V2MigrationSourceRecord' ORDER BY name; "
           "SELECT 'T', HEX(JSON_UNQUOTE(JSON_EXTRACT(" + value + ", '$.metadata.name'))), "
           "JSON_EXTRACT(" + value + ", '$.spec.availableInventory'), "
           "HEX(JSON_UNQUOTE(JSON_EXTRACT(" + value + ", '$.spec.cardVersion'))) FROM extensions WHERE name LIKE '"
           + native.PREFIX + "%' AND JSON_UNQUOTE(JSON_EXTRACT(" + value + ", '$.kind')) = 'StationCard' ORDER BY name; COMMIT;")
    old, notices, records, archives, stock, notice_objects = {}, {}, {}, {}, {}, {}
    for line in native.sql_read(pointer, sql).splitlines():
        fields = line.split('\t')
        tag, name, content, version = fields[:4]
        if tag == 'N':
            raw = bytes.fromhex(content)
            native.require(name in notices and name not in notice_objects
                           and hashlib.sha256(raw).hexdigest() == notices[name]['sha256']
                           and int(version) == notices[name]['version'], 'NOTIFICATION_SNAPSHOT_MISMATCH')
            notice_objects[name] = json.loads(raw.decode('utf-8'))
            continue
        if tag == 'T':
            source_id = bytes.fromhex(name).decode('utf-8')
            native.require(source_id not in stock, 'DUPLICATE_SOURCE_DESIGN')
            stock[source_id] = {'base': None if content in ('NULL', 'null') else int(content),
                                'name': bytes.fromhex(version).decode('utf-8')}
            continue
        native.require(name not in old and name not in notices and name not in records and name not in archives,
                       'DUPLICATE_STORE_IDENTITY')
        if tag == 'F':
            target = old if name.startswith(native.PREFIX) else notices
            native.require(name.startswith(native.PREFIX) or name.startswith(NOTICE_PREFIX), 'UNEXPECTED_FINGERPRINT_SCOPE')
            target[name] = {'sha256': content, 'version': int(version)}
        elif tag == 'D':
            native.require(name.startswith(NEW_PREFIX), 'UNEXPECTED_TARGET_SCOPE')
            raw = bytes.fromhex(content)
            records[name] = {'data': json.loads(raw.decode('utf-8')), 'version': int(version),
                             'sha256': hashlib.sha256(raw).hexdigest()}
        elif tag == 'S':
            archives[name] = {'sha256': content, 'version': int(version),
                              'taskId': bytes.fromhex(fields[4]).decode('utf-8'), 'ordinal': int(fields[5])}
        else:
            raise RuntimeError('UNEXPECTED_SQL_RESULT')
    return {'at': native.stamp(), 'runId': live.RUN, 'haloContainerId': halo['Id'],
            'haloStartedAt': halo['State']['StartedAt'], 'old': old, 'notices': notices,
            'records': records, 'archives': archives, 'sourceStock': stock, 'noticeObjects': notice_objects}


def original_fingerprints():
    native.require(native.digest(native.ARCHIVE) == native.SOURCE_SHA, 'ORIGINAL_ARCHIVE_CHANGED')
    with zipfile.ZipFile(native.ARCHIVE) as source:
        native.require(source.testzip() is None, 'ORIGINAL_ARCHIVE_CRC_FAILED')
        stores = json.loads(source.read('extensions.data').decode('utf-8'))
    result = {}
    for store in stores:
        if store['name'].startswith(native.PREFIX):
            native.require(store['name'] not in result, 'DUPLICATE_ORIGINAL_STORE')
            result[store['name']] = {'sha256': hashlib.sha256(base64.b64decode(store['data'], validate=True)).hexdigest(),
                                     'version': int(store['version'])}
    native.require(len(result) == 3309, 'ORIGINAL_OLD_COUNT_CHANGED')
    return result


def changes(before, after):
    return {'missing': len(before.keys() - after.keys()), 'added': len(after.keys() - before.keys()),
            'changed': sum(before[key] != after[key] for key in before.keys() & after.keys())}


def notification_evidence(current, before, application_ids):
    """Separate migration notification side effects from independently classified host changes.

    The original baseline has hashes, not notification bodies. Removed subscriptions therefore
    cannot all be attributed retrospectively; report that limitation without inventing their type.
    New or changed dynamic objects must still be positively classified, never broadly ignored.
    """
    previous, fingerprints, objects = before['notices'], current['notices'], current['noticeObjects']
    added = fingerprints.keys() - previous.keys()
    removed = previous.keys() - fingerprints.keys()
    changed = {name for name in fingerprints.keys() & previous.keys() if fingerprints[name] != previous[name]}
    application_reason_types = {'qsl-application-status', 'qsl-application-email-verification'}
    issues = Counter()
    classifications = Counter()

    def application_reason(reason):
        subject = reason.get('subject') or {}
        return (reason.get('reasonType') in application_reason_types
                or subject.get('apiVersion', '').split('/')[0] == 'qsl-management-v3.bi1kbu.com'
                or subject.get('name') in application_ids)

    subscriptions = [value for value in objects.values() if value['kind'] == 'Subscription']
    reasons = [value for value in objects.values() if value['kind'] == 'Reason']
    application_subscriptions = sum(application_reason(value.get('spec', {}).get('reason') or {}) for value in subscriptions)
    application_reasons = sum(application_reason(value.get('spec') or {}) for value in reasons)
    if application_subscriptions or application_reasons:
        issues['APPLICATION_NOTIFICATION_SUBSCRIPTION_OR_REASON_EXISTS'] += 1

    managed = {}
    for file in ('qsl-application-notification.yaml', 'qsl-application-email-verification.yaml'):
        path = live.ROOT / 'src/main/resources/extensions' / file
        for value in yaml.safe_load_all(path.read_text(encoding='utf-8')):
            if value['kind'] == 'ReasonType':
                # Halo's ReasonType property bean serializes its primitive boolean default.
                for prop in value['spec'].get('properties', []):
                    prop.setdefault('optional', False)
            managed[(value['kind'], value['metadata']['name'])] = value['spec']

    # Only an unchanged baseline core template can prove a new notification is a login notice.
    login_templates = [value['spec']['template'] for name, value in objects.items()
        if value['kind'] == 'NotificationTemplate'
        and value['spec']['reasonSelector']['reasonType'] == 'new-device-login'
        and name in previous and previous[name] == fingerprints[name]]

    def login_notification(spec):
        for template in login_templates:
            matches = []
            for source, target in (('title', 'title'), ('rawBody', 'rawContent')):
                parts = re.split(r'\[\(\$\{[^}]+\}\)\]', template[source])
                pattern = '.+?'.join(re.escape(part) for part in parts)
                matches.append(bool(re.fullmatch(pattern, spec.get(target, ''), re.S)))
            if all(matches):
                return True
        return False

    def only_metadata_version_changed(name, value):
        for version in (previous[name]['version'], previous[name]['version'] - 1):
            candidate = copy.deepcopy(value)
            candidate['metadata']['version'] = version
            for ascii_only in (False, True):
                raw = json.dumps(candidate, ensure_ascii=ascii_only, separators=(',', ':')).encode('utf-8')
                if hashlib.sha256(raw).hexdigest() == previous[name]['sha256']:
                    return True
        return False

    for name in sorted(added | changed):
        value = objects[name]
        kind, spec = value['kind'], value.get('spec') or {}
        identity = (kind, value['metadata']['name'])
        if kind in {'ReasonType', 'NotificationTemplate'}:
            if (identity in managed and equal(spec, managed[identity])
                    and value['metadata'].get('labels', {}).get('plugin.halo.run/plugin-name') == 'qsl-management'):
                classifications['bundledQslNotificationDefinitions'] += 1
            elif name in changed and only_metadata_version_changed(name, value):
                classifications['hostDefinitionMetadataVersionOnly'] += 1
            else:
                issues['UNCLASSIFIED_NOTIFICATION_DEFINITION_CHANGE'] += 1
        elif kind == 'Notification' and login_notification(spec):
            classifications['coreNewDeviceLoginNotifications'] += 1
        elif kind == 'Subscription':
            reason = spec.get('reason') or {}
            subject = reason.get('subject') or {}
            if (not application_reason(reason)
                    and reason.get('reasonType') in {'new-device-login', 'new-comment-on-single-page'}
                    and subject.get('apiVersion') == 'notification.halo.run/v1alpha1'
                    and subject.get('kind') == 'NonexistentKind'):
                classifications['coreDefaultSubscriptions'] += 1
            else:
                issues['UNCLASSIFIED_NOTIFICATION_DYNAMIC_CHANGE'] += 1
        else:
            issues['UNCLASSIFIED_NOTIFICATION_DYNAMIC_CHANGE'] += 1

    # Protect the source site's legacy QSL subscriptions even though host subscriptions can rotate.
    legacy = {}
    with zipfile.ZipFile(native.ARCHIVE) as archive:
        for row in json.loads(archive.read('extensions.data').decode('utf-8')):
            if not row['name'].startswith(NOTICE_PREFIX):
                continue
            raw = base64.b64decode(row['data'], validate=True)
            value = json.loads(raw.decode('utf-8'))
            reason = value.get('spec', {}).get('reason') or {}
            if (value['kind'] == 'Subscription' and isinstance(reason, dict)
                    and (reason.get('reasonType', '').startswith('qsl-')
                         or reason.get('subject', {}).get('apiVersion', '').split('/')[0]
                         in {native.OLD_GROUP, 'qsl-management.halo.run'})):
                legacy[row['name']] = hashlib.sha256(raw).hexdigest()
    legacy_unchanged = sum(name in previous and name in fingerprints
                           and previous[name]['sha256'] == sha and fingerprints[name] == previous[name]
                           for name, sha in legacy.items())
    if legacy_unchanged != len(legacy):
        issues['LEGACY_QSL_NOTIFICATION_SUBSCRIPTION_CHANGED'] += 1
    removed_subscriptions = sum('/subscriptions/' in name for name in removed)
    if len(removed) != removed_subscriptions:
        issues['UNCLASSIFIED_NOTIFICATION_REMOVAL'] += 1
    summary = {'migrationNotificationCheckPassed': not issues,
               'applicationSubscriptions': application_subscriptions, 'applicationReasons': application_reasons,
               'currentReasonObjects': len(reasons), 'legacyQslSubscriptions': len(legacy),
               'unchangedLegacyQslSubscriptions': legacy_unchanged,
               'classifiedHostChanges': dict(classifications),
               'removedHostSubscriptionsWithUnavailableBaselineBody': removed_subscriptions,
               'wholeHostNotificationNamespaceUnchanged': not (added or changed or removed),
               'limitation': 'Baseline saved fingerprints only; removed host subscription reason types cannot be reconstructed. '
                             'Consumed transient Reasons and external email delivery are not a historical delivery ledger.'}
    return summary, issues


def digest(*values):
    result = hashlib.sha256()
    for value in values:
        raw = None if value is None else value.encode('utf-8')
        result.update(struct.pack('>i', -1 if raw is None else len(raw)))
        if raw is not None:
            result.update(raw)
    return result.hexdigest()


def java_uuid(raw):
    return str(uuid.UUID(bytes=hashlib.md5(raw).digest(), version=3))


def target_id(plan_id, *parts):
    return 'v2-' + java_uuid(digest(plan_id, *parts).encode('utf-8'))


def canonical_target(value):
    result = copy.deepcopy(value)
    result.get('metadata', {}).pop('version', None)
    result.get('metadata', {}).pop('creationTimestamp', None)
    return result


def equal(left, right):
    # Preserve null versus absence and JSON types; bool is not an integer despite Python equality.
    return not native.changed_paths(left, right)


def records_by_kind(snap):
    result = defaultdict(list)
    for record in snap['records'].values():
        result[record['data']['kind']].append(record['data'])
    return result


def write_report(path, report):
    live.PRIVATE.mkdir(parents=True, exist_ok=True)
    native.save(path, report, exclusive=True)


def baseline():
    native.require(not BASELINE.exists(), 'BASELINE_ALREADY_EXISTS')
    current = snapshot()
    original = original_fingerprints()
    native.require(current['old'].keys() == original.keys()
                   and all(value['sha256'] == original[name]['sha256'] for name, value in current['old'].items()),
                   'OLD_SOURCE_BYTES_DIFFER_FROM_ORIGINAL')
    # Native restoration resets the database row version to zero, while preserving the data
    # bytes (including embedded metadata.version). Freeze row versions against this restored
    # site's pre-upgrade evidence, never against the source site's independent storage clock.
    prior = json.loads(BEFORE_UPGRADE.read_text(encoding='utf-8'))['oldObjects']
    prior_fingerprints = {name: {key: value[key] for key in ('sha256', 'version')} for name, value in prior.items()}
    native.require(current['old'] == prior_fingerprints, 'OLD_SOURCE_CHANGED_SINCE_PREUPGRADE')
    by_kind = records_by_kind(current)
    native.require(not any(kind not in CONTROL_KINDS for kind in by_kind), 'BASELINE_BUSINESS_NOT_EMPTY')
    native.require(all(job.get('state') in {'PREVIEWING', 'READY', 'FAILED'} for job in by_kind['V2MigrationJob']),
                   'BASELINE_MUST_PRECEDE_CONFIRMATION')
    report = {key: current[key] for key in ('at', 'runId', 'haloContainerId', 'haloStartedAt', 'old', 'notices')}
    original_version_differences = sum(value['version'] != original[name]['version'] for name, value in current['old'].items())
    report.update(sourceArchiveSha256=native.SOURCE_SHA, oldExactCount=3309, businessBefore=0,
                  preupgradeEvidenceSha256=native.digest(BEFORE_UPGRADE),
                  originalStorageVersionDifferences=original_version_differences,
                  scope='Immutable fingerprints before confirmation; no business writes or login')
    write_report(BASELINE, report)
    print(json.dumps({'passed': True, 'stage': 'baseline', 'oldExactCount': 3309, 'businessBefore': 0,
                      'originalStorageVersionDifferences': original_version_differences,
                      'changedSincePreupgrade': 0,
                      'nativeNotificationObjectsBefore': len(current['notices'])}, ensure_ascii=False))


def check_result(current, before):
    issues = Counter()

    def check(condition, code):
        if not condition:
            issues[code] += 1
        return bool(condition)

    check(before.get('runId') == live.RUN and current['runId'] == live.RUN, 'RUN_ID_MISMATCH')
    check(before.get('sourceArchiveSha256') == native.SOURCE_SHA, 'BASELINE_SOURCE_MISMATCH')
    check(native.digest(native.ARCHIVE) == native.SOURCE_SHA, 'ORIGINAL_ARCHIVE_CHANGED')
    old_changes = changes(before['old'], current['old'])
    check(len(current['old']) == 3309 and not any(old_changes.values()), 'OLD_SOURCE_BYTES_OR_VERSIONS_CHANGED')
    notice_changes = changes(before['notices'], current['notices'])
    by_kind = records_by_kind(current)
    completed = [job for job in by_kind['V2MigrationJob'] if job.get('state') == 'COMPLETED']
    check(len(completed) == 1, 'EXPECTED_ONE_COMPLETED_JOB')
    check(not any(job.get('state') in {'RUNNING', 'PAUSED', 'PREVIEWING'} for job in by_kind['V2MigrationJob']),
          'UNFINISHED_MIGRATION_EXISTS')
    if len(completed) != 1:
        return {'passed': False, 'issues': dict(issues), 'oldChanges': old_changes,
                'notificationChanges': notice_changes}, {}
    job = completed[0]
    job_id = job['metadata']['name']
    target = job['targets']
    check(job.get('initialized') is True and job.get('completed') == 1248 and job.get('total') == 1248,
          'JOB_TOTAL_OR_INITIALIZATION_MISMATCH')
    check(target.get('taskId') == job_id and target.get('count') == 1248, 'TARGET_DESCRIPTOR_MISMATCH')
    check(job.get('source', {}).get('taskId') == job_id and job.get('source', {}).get('count') == 1459,
          'SOURCE_DESCRIPTOR_MISMATCH')
    archive = [value for value in current['archives'].values() if value['taskId'] == job_id]
    check(len(archive) == 1459 and sorted(value['ordinal'] for value in archive) == list(range(1459)),
          'SOURCE_ARCHIVE_INCOMPLETE')
    items = sorted((item for item in by_kind['V2MigrationItem'] if item.get('spec', {}).get('taskId') == job_id),
                   key=lambda value: value['spec']['ordinal'])
    check(len(items) == 1248 and [item['spec']['ordinal'] for item in items] == list(range(1, 1249)),
          'TARGET_MANIFEST_INCOMPLETE')
    expected_counts = Counter()
    actual_index = {(value['data']['kind'], value['data']['metadata']['name']): value['data']
                    for value in current['records'].values()}
    hash_parts = [job_id, target['callsignId'], str(target['count'])]
    exact_targets = 0
    target_identities = set()
    for item in items:
        spec = item['spec']
        ordinal = spec['ordinal']
        expected_counts[spec['targetKind']] += 1
        identity = (spec['targetKind'], spec['targetName'])
        check(identity not in target_identities, 'DUPLICATE_TARGET_IDENTITY')
        target_identities.add(identity)
        check(item.get('state') == 'WRITTEN', 'TARGET_ITEM_NOT_WRITTEN')
        check(hashlib.sha256(spec['expectedJson'].encode('utf-8')).hexdigest() == spec['sha256'], 'TARGET_JSON_HASH_MISMATCH')
        expected = json.loads(spec['expectedJson'])
        check((expected.get('kind'), expected.get('metadata', {}).get('name')) == identity, 'TARGET_EXPECTED_IDENTITY_MISMATCH')
        actual = actual_index.get(identity)
        if check(actual is not None and equal(canonical_target(expected), canonical_target(actual)), 'TARGET_CONTENT_MISMATCH'):
            exact_targets += 1
        annotations = item.get('metadata', {}).get('annotations', {})
        check(annotations.get('qsl-management/migration-manifest-sha256') == target['manifestHash']
              and annotations.get('qsl-management/migration-manifest-count') == str(target['count'])
              and annotations.get('qsl-management/migration-callsign-id') == target['callsignId'], 'ITEM_MANIFEST_BINDING_MISMATCH')
        hash_parts.extend([str(ordinal), spec['targetKind'], spec['targetName'], spec['sha256']])
    check(digest(*hash_parts) == target['manifestHash'], 'TARGET_MANIFEST_HASH_MISMATCH')
    actual_counts = {kind: len(by_kind[kind]) for kind in TARGET_COUNTS}
    check(dict(expected_counts) == TARGET_COUNTS and actual_counts == TARGET_COUNTS, 'TARGET_COUNTS_MISMATCH')
    check(not set(by_kind) - set(TARGET_COUNTS) - CONTROL_KINDS - {'DailyAudit'}, 'UNEXPECTED_BUSINESS_KIND')

    choices = job['choices']
    instance = actual_index.get(('CallsignInstance', target['callsignId']))
    check(instance is not None, 'INSTANCE_MISSING')
    if instance:
        check(instance['spec'].get('ownerUsername') == job['spec']['actor'] == choices['owner']
              and instance['spec'].get('ownerAccountCreatedAt') == job['spec']['accountCreatedAt'] == choices['ownerAccountCreatedAt']
              and instance['spec'].get('createdAt') == choices['confirmedAt'], 'FIXED_OWNER_IDENTITY_MISMATCH')
        check(instance.get('createdBySuperuser') is True, 'SUPERUSER_CREATION_FACT_MISSING')
    for kind in ('Activity', 'CardDesign', 'Qso', 'Card', 'ReceivedItem', 'CardApplication', 'CardDesignOrder'):
        check(all(value['spec'].get('callsignId') == target['callsignId'] for value in by_kind[kind]), 'INSTANCE_SCOPE_MISMATCH')

    cards = by_kind['Card']
    applications = by_kind['CardApplication']
    notice_evidence, notice_issues = notification_evidence(current, before,
        {application['metadata']['name'] for application in applications})
    issues.update(notice_issues)
    occupied = Counter(card['spec']['cardDesignId'] for card in cards if card['spec'].get('released') is False)
    converted = defaultdict(set)
    for card in cards:
        source = card.get('applicationSource')
        if source:
            check(source['item'] not in converted[source['applicationId']], 'APPLICATION_ITEM_DUPLICATE')
            check(source['commandId'] == java_uuid((source['applicationId'] + ':card:' + str(source['item'])).encode('utf-8')),
                  'APPLICATION_CARD_COMMAND_MISMATCH')
            converted[source['applicationId']].add(source['item'])
    reserved = Counter()
    for application in applications:
        if application['state'] in {'REJECTED', 'COMPLETED'} and application.get('pendingAudit') is None:
            continue
        ended = {result['number'] for result in application.get('itemResults', []) if result['state'] == 'ENDED'}
        for allocation in application.get('allocations', []):
            if allocation['number'] not in converted[application['metadata']['name']] | ended:
                reserved[allocation['cardDesignId']] += 1
    inventory = []
    for design in by_kind['CardDesign']:
        spec = design['spec']
        name = design['metadata']['name']
        total, used, held = spec['totalQuantity'], occupied[name], reserved[name]
        available = total - used - held
        check(type(total) is int and total >= used + held, 'STOCK_SHORTFALL_OR_INVALID_TOTAL')
        source_id = next((key for key in choices['designs'] if target_id(job_id, 'design', key) == name), None)
        check(source_id is not None, 'DESIGN_REVIEW_BINDING_MISSING')
        source = current['sourceStock'].get(source_id)
        check(source is not None, 'SOURCE_STOCK_MISSING')
        if source is not None and source_id is not None:
            counted = choices['designs'][source_id].get('countedBlankCards')
            check(counted is not None or type(source['base']) is int and source['base'] >= 0, 'UNKNOWN_SOURCE_STOCK')
            expected_total = used + counted if counted is not None else max(source['base'], used)
            check(total == expected_total, 'SOURCE_STOCK_RECONCILIATION_MISMATCH')
        inventory.append({'sourceId': source_id, 'targetId': name, 'designName': spec['name'],
                          'total': total, 'occupied': used, 'reserved': held, 'available': available})
    for design_name, used in [('202102', 1), ('202603', 175)]:
        matches = [row for row in inventory if row['designName'].strip() == design_name]
        check(len(matches) == 1 and matches[0]['total'] == used and matches[0]['occupied'] == used
              and matches[0]['available'] == 0 and matches[0]['reserved'] == 0, 'APPROVED_STOCK_FLOOR_MISMATCH')

    received = {item['metadata']['name']: item for item in by_kind['ReceivedItem']}
    links = [(card['metadata']['name'], link) for card in cards for link in card.get('receivedLinks', [])
             if link.get('unlink') is None]
    linked_received = Counter(link['receivedItemId'] for _, link in links)
    check(len(links) == 208 and len(linked_received) == 208 and all(count == 1 for count in linked_received.values()),
          'RECEIVED_LINK_COUNTS_MISMATCH')
    selected = choices.get('receivedLinks', {})
    check(len(selected) == 30 and all(choice.get('cardId') is not None for choice in selected.values()), 'THIRTY_CONFIRMED_LINKS_REQUIRED')
    actual_pairs = {(card_id, link['receivedItemId']) for card_id, link in links}
    for source_id, choice in selected.items():
        if choice.get('cardId') is not None:
            check((target_id(job_id, 'card', choice['cardId']), target_id(job_id, 'received', source_id)) in actual_pairs,
                  'CONFIRMED_RECEIVED_LINK_MISMATCH')
    check(len(links) - len(selected) == 178, 'UNIQUE_RECEIVED_LINKS_MISMATCH')
    for _, link in links:
        item = received.get(link['receivedItemId'])
        check(item is not None and link['receivedNumber'] == 'R-' + str(item['spec']['sequence']).zfill(6),
              'RECEIVED_LINK_NUMBER_MISMATCH')
    sequences = [item['spec']['sequence'] for item in received.values()]
    floor = instance.get('receivedSequenceFloor') if instance else None
    check(len(sequences) == len(set(sequences)) == 280 and all(type(value) is int and 0 < value <= 282 for value in sequences),
          'RECEIVED_SEQUENCE_MISMATCH')
    next_number = max([floor or 0] + sequences) + 1
    check(floor == 282 and next_number == 283, 'RECEIVED_SEQUENCE_FLOOR_MISMATCH')
    backend_only = sum(application.get('progressToken') is None and application.get('notificationSubscription') is None
                       and application.get('notifications', []) == [] and application.get('corrections', []) == []
                       and application.get('fulfilment') is None for application in applications)
    check(backend_only == 43, 'APPLICATION_PUBLIC_ACCESS_OR_NOTIFICATION_PRESENT')
    check(not by_kind['ApplicationSettings'] and not by_kind['ApplicationSiteSettings'], 'PUBLIC_SETTINGS_CREATED')
    audits = [event for day in by_kind['DailyAudit'] for event in day.get('spec', {}).get('entries', [])
              if event.get('id') == job_id + ':COMPLETE_V2_MIGRATION']
    check(len(audits) == 1 and audits[0].get('actor') == job['spec']['actor']
          and audits[0].get('callsignId') == target['callsignId'], 'COMPLETION_AUDIT_MISMATCH')
    summary = {'passed': not issues, 'stage': 'completed-migration', 'oldExactCount': len(current['old']),
               'oldChanges': old_changes, 'targetCounts': actual_counts, 'exactTargets': exact_targets,
               'sourceArchiveCount': len(archive), 'inventoryDesigns': len(inventory),
               'occupiedCards': sum(occupied.values()), 'reservedCards': sum(reserved.values()),
               'availableCards': sum(row['available'] for row in inventory),
               'receivedLinks': len(links), 'selectedLinks': len(selected), 'uniqueLinks': len(links) - len(selected),
               'receivedSequenceFloor': floor, 'nextReceivedSequence': next_number, 'backendOnlyApplications': backend_only,
               'applicationStates': dict(Counter(app['state'] for app in applications)),
               'notificationChanges': notice_changes, 'notificationEvidence': notice_evidence,
               'completionAuditCount': len(audits), 'issues': dict(issues),
               'scope': 'Read-only storage evidence; no login, allocation, business mutation or mail operation'}
    private = {'jobId': job_id, 'targetDescriptor': target, 'sourceDescriptor': job['source'],
               'inventory': inventory, 'targetFingerprints': {name: {key: item[key] for key in ('sha256', 'version')}
                   for name, item in current['records'].items()}, 'sourceArchiveFingerprints': current['archives']}
    return summary, private


def verify(label):
    native.require(re.fullmatch('[a-z0-9-]+', label or ''), 'INVALID_EVIDENCE_LABEL')
    output = live.PRIVATE / ('migration-verify-' + label + '.json')
    native.require(BASELINE.is_file() and not output.exists(), 'BASELINE_REQUIRED_OR_OUTPUT_ALREADY_EXISTS')
    before = json.loads(BASELINE.read_text(encoding='utf-8'))
    current = snapshot()
    summary, private = check_result(current, before)
    write_report(output, {'at': current['at'], 'runId': live.RUN, 'haloContainerId': current['haloContainerId'],
                          'haloStartedAt': current['haloStartedAt'], 'summary': summary, 'private': private})
    print(json.dumps(summary, ensure_ascii=False, sort_keys=True))
    native.require(summary['passed'], 'READONLY_MIGRATION_CHECK_FAILED')


def files(label):
    native.require(re.fullmatch('[a-z0-9-]+', label or ''), 'INVALID_EVIDENCE_LABEL')
    output = live.PRIVATE / ('migration-files-' + label + '.json')
    native.require(not output.exists(), 'FILE_EVIDENCE_ALREADY_EXISTS')
    pointer, halo = native.guarded(live.RUN)
    native.require(native.digest(native.ARCHIVE) == native.SOURCE_SHA, 'ORIGINAL_ARCHIVE_CHANGED')
    expected = {}
    with zipfile.ZipFile(native.ARCHIVE) as source:
        for entry in source.infolist():
            if entry.is_dir() or not entry.filename.startswith('workdir/attachments/'):
                continue
            native.require('..' not in entry.filename.split('/'), 'UNSAFE_ORIGINAL_ATTACHMENT_PATH')
            path = '/root/.halo2/' + entry.filename.removeprefix('workdir/')
            native.require(path not in expected, 'DUPLICATE_ORIGINAL_ATTACHMENT_PATH')
            with source.open(entry) as content:
                expected[path] = hashlib.file_digest(content, 'sha256').hexdigest()
    native.require(len(expected) == 351, 'ORIGINAL_LOCAL_FILE_COUNT_CHANGED')
    # Identical read-only traversal to native.files; null delimiters preserve unusual filenames.
    raw = native.docker('exec', pointer['container'], 'find', '/root/.halo2/attachments', '-type', 'f',
                        '-exec', 'sha256sum', '-z', '{}', '+', binary=True)
    actual = {}
    for row in raw.split(b'\0'):
        if not row:
            continue
        native.require(len(row) > 66 and row[64:66] == b'  ', 'UNEXPECTED_FILE_HASH_FORMAT')
        path = row[66:].decode('utf-8')
        sha256 = row[:64].decode('ascii')
        native.require(path.startswith('/root/.halo2/attachments/') and path not in actual,
                       'UNEXPECTED_OR_DUPLICATE_ATTACHMENT_PATH')
        native.require(re.fullmatch('[a-f0-9]{64}', sha256), 'INVALID_ATTACHMENT_SHA256')
        actual[path] = sha256
    missing = sorted(expected.keys() - actual.keys())
    changed = sorted(path for path in expected.keys() & actual.keys() if expected[path] != actual[path])
    added = sorted(actual.keys() - expected.keys())
    # Recheck the run after traversal; a concurrent restart must not be labeled the prior process.
    _, after = native.guarded(live.RUN)
    same_process = after['Id'] == halo['Id'] and after['State']['StartedAt'] == halo['State']['StartedAt']
    source_unchanged = native.digest(native.ARCHIVE) == native.SOURCE_SHA
    summary = {'passed': not missing and not changed and same_process and source_unchanged,
               'stage': 'original-local-attachments', 'expectedLocalFiles': len(expected),
               'matchingSha256': len(expected) - len(missing) - len(changed),
               'missing': len(missing), 'changed': len(changed), 'additionalLocalFiles': len(added),
               'sameHaloProcessDuringRead': same_process, 'originalArchiveUnchanged': source_unchanged,
               'externalFilesNotFetched': True,
               'scope': 'Read-only original file hashes; not business or migration-completion validation'}
    write_report(output, {'at': native.stamp(), 'runId': live.RUN, 'label': label,
                          'haloContainerId': halo['Id'], 'haloStartedAt': halo['State']['StartedAt'],
                          'sourceArchiveSha256': native.SOURCE_SHA, 'summary': summary,
                          'private': {'expected': expected, 'actual': actual, 'missing': missing,
                                      'changed': changed, 'additional': added}})
    print(json.dumps(summary, ensure_ascii=False, sort_keys=True))
    native.require(summary['passed'], 'READONLY_ATTACHMENT_CHECK_FAILED')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=('baseline', 'verify', 'files'))
    parser.add_argument('--label', default='after-completion')
    args = parser.parse_args()
    try:
        if args.action == 'baseline':
            baseline()
        elif args.action == 'verify':
            verify(args.label)
        else:
            files(args.label)
    except Exception as error:
        # Never print SQL output, source/target JSON, paths from underlying errors, or credentials.
        code = str(error) if re.fullmatch('[A-Z_]+', str(error)) else type(error).__name__
        print(json.dumps({'passed': False, 'issue': code}, ensure_ascii=False))
        raise SystemExit(1) from None
