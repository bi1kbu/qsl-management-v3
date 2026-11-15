"""Prepare a private, read-only CSV fixture for the opt-in Java migration checks.

This is not an import endpoint. CSV lacks original Extension metadata and files.
Field placement follows 2.3.35 QslImportExportJobService; absent values stay absent.
"""
import argparse
import base64
import csv
import hashlib
import io
import json
import re
from collections import Counter
from pathlib import Path
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
GROUP = 'qsl-management.bi1kbu.com/v1alpha1'


def boolean(value):
    if not value.strip():
        return None
    if value.strip().lower() not in ('true', 'false'):
        raise ValueError('Invalid exported boolean; no coercion applied')
    return value.strip().lower() == 'true'


def packed_items(value, fields):
    result = []
    for part in value.split(',') if value else []:
        parts = part.split('.')
        if len(parts) != len(fields):
            raise ValueError('Invalid QSL application backup item')
        values = [base64.b64decode(p + '=' * (-len(p) % 4), altchars=b'-_',
                                  validate=True).decode('utf-8') for p in parts]
        result.append(dict(zip(fields, values)))
    return result


def objects(rows, kind, status_fields=(), booleans=(), packed=None):
    result = []
    for row in rows:
        identity = next(iter(row))
        if not identity.startswith('id#') or not row[identity]:
            raise ValueError('Missing source identity')
        spec, status = {}, {}
        for key, value in row.items():
            if key == identity:
                continue
            if key in booleans:
                value = boolean(value)
            elif packed and key in packed:
                value = packed_items(value, packed[key])
            else:
                value = value if value.strip() else None
            (status if key in status_fields else spec)[key] = value
        result.append({'apiVersion': GROUP, 'kind': kind,
                       'metadata': {'name': row[identity]}, 'spec': spec, 'status': status})
    return result


def versions(value):
    return list(dict.fromkeys(p.strip() for p in re.split('[,，、;；]', value) if p.strip()))


def physical_versions(row):
    selected = versions(row['cardVersion'])
    suppressed = '不发卡' in selected or (
        not selected and row['businessRemarks'].strip() == '不创建卡片'
        and not row['cardDate'].strip() and not row['cardTime'].strip())
    if suppressed:
        if ('不发卡' in selected and len(selected) != 1) or not row['qsoRecordName'].strip() or any(
                row[field].strip() not in ('', 'QSO') for field in ('cardType', 'sceneType')):
            raise ValueError('Nonphysical source declaration requires review; no inventory count inferred')
        return None
    if not selected:
        raise ValueError('Physical source card has no design; no inventory count inferred')
    return selected


def prepare(archive, browser_zone):
    before = hashlib.sha256(archive.read_bytes()).hexdigest()
    with ZipFile(archive) as z:
        rows = {}
        for name in z.namelist():
            if not name.endswith('.csv'):
                continue
            if name in rows:
                raise ValueError('Duplicate dataset')
            reader = csv.DictReader(io.StringIO(z.read(name).decode('utf-8-sig'), newline=''))
            rows[name] = list(reader)
            if any(None in row or None in row.values() for row in rows[name]):
                raise ValueError('Malformed CSV row')
            identities = [r[next(iter(r))] for r in rows[name]]
            if len(set(identities)) != len(identities):
                raise ValueError('Duplicate source identity; no row silently overwritten')

    qso = objects(rows['qso-record.csv'], 'QsoRecord', ('autoCreated', 'source'), ('autoCreated',))
    cards = objects(rows['card-record.csv'], 'CardRecord', ('flowStatus',),
                    ('cardSent', 'cardIssued', 'envelopePrinted', 'cardReceived', 'receiptConfirmed'))
    received = objects(rows['receive-record.csv'], 'ReceiveRecord', ('syncStatus',))
    eye_status = ('reviewStatus', 'reviewReason', 'reviewedBy', 'reviewedAt', 'reviewMailStatus',
                  'reviewMailSentAt', 'reviewMailLastError', 'reviewMailTargetEmail', 'cardCreated',
                  'cardCreatedAt', 'cardCreatedBy', 'createdCardRecordName')
    applications = objects(rows['exchange-request-review.csv'], 'ExchangeRequest', eye_status,
                           ('useBureau', 'cardCreated'))
    applications += objects(rows['qsl-card-request.csv'], 'QslCardRequest',
                            tuple(k for k in eye_status if not k.startswith('cardCreated'))
                            + ('cardCreationStatus', 'createdCards'), packed={
                                'qsoItems': ('qsoRecordName', 'cardVersion'),
                                'createdCards': ('qsoRecordName', 'cardVersion', 'cardRecordName',
                                                 'creationStatus', 'lastError')})
    counter = rows['system-setting.csv'][0]['receiveRecordSequence']
    fixture = {'qso': qso, 'cards': cards, 'received': received, 'applications': applications,
               'activities': {r['id#offline-activity']: r['activityName'] for r in rows['offline-activity.csv']},
               'receiveCounter': int(counter) if counter else None, 'browserTimeZone': browser_zone}
    occupied = Counter()
    split_rows = nonphysical = 0
    for row in rows['card-record.csv']:
        selected = physical_versions(row)
        if selected is None:
            nonphysical += 1
            continue
        split_rows += len(selected) > 1
        occupied.update(selected)
    # This section describes source arithmetic, not successful target creation or final inventory.
    designs = []
    known_designs = set()
    for index, row in enumerate(rows['station-card.csv'], 1):
        name = row['cardVersion']
        known_designs.add(name)
        base = int(row['availableInventory']) if row['availableInventory'] else None
        used = occupied[name]
        designs.append({'sourceRow': index, 'oldBase': base, 'physicalCardCandidates': used,
                        'differenceBeforeReservations': None if base is None else base - used,
                        'requiresPhysicalCount': base is None or base < used})
    old_cards = {r['id#card-record']: r for r in rows['card-record.csv']}
    qso_ids = {r['id#qso-record'] for r in rows['qso-record.csv']}
    relations = Counter()
    missing_rows = []
    for index, row in enumerate(rows['receive-record.csv'], 1):
        refs = versions(row['outboundCardNames'])
        if any(ref not in old_cards for ref in refs):
            missing_rows.append(index)
            continue
        candidates = 0
        for ref in refs:
            candidates += len(physical_versions(old_cards[ref]) or [])
        category = ('multiplePhysicalCandidates' if candidates > 1 else
                    'uniquePhysicalCandidate' if candidates == 1 else
                    'nonphysicalReference' if refs else 'noReference')
        relations[category] += 1
    qso_card_refs = Counter(r['qsoRecordName'] for r in rows['card-record.csv']
                            if r['qsoRecordName'] and r['cardType'] == 'QSO'
                            and physical_versions(r))
    report = {'archiveSha256': before, 'datasets': {k: len(v) for k, v in rows.items()},
              'scope': 'CSV field-level dry run; no Halo writes, files or original metadata',
              'browserZone': browser_zone, 'zoneEvidence': 'Explicit test input, not captured from browser',
              'sourceRelations': {**relations, 'missingCardReferenceRows': missing_rows,
                                  'qsoReferencesMissing': sum(q not in qso_ids for q in qso_card_refs),
                                  'qsosWithMultiplePhysicalSourceRows': sum(n > 1 for n in qso_card_refs.values())},
              'cardSourceArithmetic': {'nonphysicalRows': nonphysical, 'splitRows': split_rows,
                                      'physicalCardCandidates': sum(occupied.values()),
                                      'unknownDesignCount': len(set(occupied) - known_designs),
                                      'designs': designs}}
    if hashlib.sha256(archive.read_bytes()).hexdigest() != before:
        raise RuntimeError('Source archive changed during inspection')
    report['sourceUnchanged'] = True
    return fixture, report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('archive', type=Path)
    parser.add_argument('--browser-zone', required=True, help='Explicit dry-run timezone, not auto-detected')
    args = parser.parse_args()
    fixture, report = prepare(args.archive.resolve(strict=True), args.browser_zone)
    private_dir = ROOT / '.dev' / 'fut07-real'
    private_dir.mkdir(parents=True, exist_ok=True)
    for name, content in (('fixture.json', fixture), ('source-report.json', report)):
        (private_dir / name).write_text(json.dumps(content, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    print(json.dumps(report, ensure_ascii=False, indent=2))


if __name__ == '__main__':
    main()
