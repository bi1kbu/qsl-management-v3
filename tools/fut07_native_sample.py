"""Read a Halo native ZIP into private migration fixtures; never restore or send mail."""
import argparse
import base64
from collections import Counter
import hashlib
import json
from pathlib import Path
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
OLD_GROUP = 'qsl-management.bi1kbu.com'


def sha256(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def prepare(archive, browser_zone, server_zone=None):
    before = sha256(archive)
    old = []
    attachment_objects = []
    counts, target_counts = Counter(), Counter()
    versions = []
    identities = set()
    with ZipFile(archive) as z:
        if z.namelist().count('extensions.data') != 1:
            raise ValueError('Native ExtensionStore entry is missing or duplicated')
        if z.testzip() is not None:
            raise ValueError('Backup CRC verification failed')
        stores = json.loads(z.read('extensions.data').decode('utf-8'))
        if not isinstance(stores, list):
            raise ValueError('Native ExtensionStore array required')
        for store in stores:
            data = json.loads(base64.b64decode(store['data'], validate=True).decode('utf-8'))
            group = data.get('apiVersion', '').split('/')[0]
            if group == 'qsl-management-v3.bi1kbu.com':
                target_counts[data['kind']] += 1
            if data.get('kind') == 'Plugin' and data.get('metadata', {}).get('name') == 'qsl-management':
                versions.append(data['spec']['version'])
            if group == 'storage.halo.run' and data.get('kind') == 'Attachment':
                attachment_objects.append(data)
            if group != OLD_GROUP:
                continue
            key = (data['apiVersion'], data['kind'], data['metadata']['name'])
            if key in identities:
                raise ValueError('Duplicate old QSL object identity')
            identities.add(key)
            counts[data['kind']] += 1
            if data['kind'] == 'QslAuditLog':
                continue  # Explicit user decision: historical logs are not migrated.
            if not isinstance(store['version'], int):
                raise ValueError('Invalid persisted object version')
            # Same precedence as Halo JSONExtensionConverter: persisted store version is authoritative.
            data['metadata']['version'] = store['version']
            old.append(data)
        entries = z.infolist()
        summary = {'archiveSha256': before, 'archiveBytes': archive.stat().st_size,
                   'uncompressedBytes': sum(i.file_size for i in entries), 'zipEntryCount': len(entries),
                   'crcValid': True, 'extensionStoreCount': len(stores), 'qslPluginVersions': versions,
                   'oldQslCounts': counts, 'targetQslCounts': target_counts,
                   'attachmentFileCount': sum(i.filename.startswith('workdir/attachments/')
                                              and not i.is_dir() for i in entries),
                   'scope': 'Native archive read-only preflight; no Halo restore or target writes',
                   'browserZone': browser_zone, 'serverZone': server_zone,
                   'zoneEvidence': 'Explicit test input, not captured from browser'}
    if sha256(archive) != before:
        raise RuntimeError('Source archive changed during read-only inspection')
    summary['sourceUnchanged'] = True
    by_kind = lambda kind: [d for d in old if d['kind'] == kind]
    settings = by_kind('SystemSetting')
    if len(settings) != 1:
        raise ValueError('Source SystemSetting identity needs review')
    designs = by_kind('StationCard')
    attachment_names = {d.get('spec', {}).get('imageAttachmentName') for d in designs}
    attachment_names.discard(None)
    attachment_names.discard('')
    attachments = [d for d in attachment_objects if d.get('metadata', {}).get('name') in attachment_names]
    selected_names = [d['metadata']['name'] for d in attachments]
    if len(set(selected_names)) != len(selected_names):
        raise ValueError('Duplicate referenced Attachment identity')
    summary['designCount'] = len(designs)
    summary['designAttachmentCount'] = len(attachments)
    summary['missingDesignAttachmentCount'] = len(attachment_names - set(selected_names))
    fixture = {'sourceFormat': 'HALO_NATIVE', 'nativeSources': old, 'qso': by_kind('QsoRecord'),
               'cards': by_kind('CardRecord'), 'received': by_kind('ReceiveRecord'),
               'designs': designs, 'attachments': attachments,
               'addressBook': by_kind('AddressBookEntry'),
               'equipmentCatalog': by_kind('EquipmentCatalogEntry'), 'bureaus': by_kind('BureauEntry'),
               'stationEquipment': by_kind('StationEquipment'), 'stationProfiles': by_kind('StationProfile'),
               'applications': by_kind('ExchangeRequest') + by_kind('QslCardRequest'),
               'activities': {d['metadata']['name']: d['spec']['activityName'] for d in by_kind('OfflineActivity')},
               'receiveCounter': settings[0].get('spec', {}).get('receiveRecordSequence'),
               'browserTimeZone': browser_zone, 'serverTimeZone': server_zone}
    return fixture, summary


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('archive', type=Path)
    parser.add_argument('--browser-zone', required=True, help='Explicit dry-run timezone')
    parser.add_argument('--server-zone', help='Explicitly confirmed old server timezone; absence remains unknown')
    parser.add_argument('--output-dir', required=True, type=Path,
                        help='New private directory under .dev; must not already exist')
    args = parser.parse_args()
    folder = args.output_dir.resolve()
    private_root = (ROOT / '.dev').resolve()
    if not folder.is_relative_to(private_root) or folder == private_root:
        raise ValueError('Output must be a new directory under the workspace .dev directory')
    if folder.exists():
        raise FileExistsError('Private output directory already exists; choose a new directory')
    fixture, report = prepare(args.archive.resolve(strict=True), args.browser_zone, args.server_zone)
    folder.mkdir(parents=True, exist_ok=False)
    for name, data in (('fixture.json', fixture), ('source-report.json', report)):
        with (folder / name).open('x', encoding='utf-8', newline='\n') as stream:
            stream.write(json.dumps(data, ensure_ascii=False, indent=2) + '\n')
    print(json.dumps(report, ensure_ascii=False, indent=2))


if __name__ == '__main__':
    main()
