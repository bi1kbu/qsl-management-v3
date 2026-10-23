"""M3-05 import-only MODE edit checks for ordinary package 3.0.0-m3.5.2.

Only isolated Halo 8091 and newly created synthetic business data are used.
Run smoke, optionally smoke --resume after a failure, then readback after an
actual ordinary-package restart. No deployment, role/grant changes or restart
is performed. The original M3-05 and rules fixtures remain untouched.
"""

import argparse
from datetime import datetime, timezone
import sys

import m3_05_smoke as shared


FIXTURE = shared.ROOT / '.dev/m3-05-mode-fixture.json'
VERSION = '3.0.0-m3.5.2'
# Both values are explicitly listed in AdifValues.IMPORT_ONLY_MODES.
IMPORTED_MODE = 'C4FM'
OTHER_OLD_MODE = 'DSTAR'
CURRENT_MODE = 'FM'
shared.FIXTURE = FIXTURE
call = shared.call
check = shared.check


def source(owner):
    return call('GET', shared.base() + '/qsos/' + shared.SAVED['historical']['qsoId'] + '/sources',
                user=owner, label='read unchanged import source provenance')


def imported_receipt(owner):
    return shared.importing.entries(owner, shared.SAVED['instance']['callsignId'],
                                    shared.SAVED['import']['id'], 'M305 mode receipt')


def snapshot(owner):
    return {'qso': shared.get_qso(owner, 'historical'),
            'card': shared.get_card(owner, 'historicalCard'),
            'stock': shared.stock(owner), 'sources': source(owner),
            'importTask': call('GET', shared.base() + '/imports/' + shared.SAVED['import']['id'],
                               user=owner, label='read original MODE import task'),
            'importEntries': imported_receipt(owner)}


def deployed_version(admin):
    shared.STEP = 'verify ordinary package version before MODE integration'
    plugin = call('GET', '/apis/plugin.halo.run/v1alpha1/plugins/qsl-management', user=admin,
                  label='read deployed plugin version')
    check(plugin['spec']['version'] == VERSION and plugin.get('status', {}).get('phase') == 'STARTED',
          'ordinary package ' + VERSION + ' is started')


def prepare(owner):
    shared.STEP = 'create dedicated instance and import C4FM QSO'
    first = shared.create_once('instance', shared.API + '/instances', {'callsign': 'BI1M305'}, owner)
    design = shared.create_once('design', shared.base() + '/carddesigns',
                                {'name': 'M305 historical MODE'}, owner)
    batch = shared.create_once('stock', shared.base() + '/cardbatches',
                               {'cardDesignId': design['cardDesignId'], 'name': 'M305 MODE stock',
                                'totalQuantity': 3, 'initialAvailable': 3}, owner)
    saved = shared.SAVED
    if 'import' not in saved:
        raw = shared.importing.adi([[('CALL', 'BG4M305'), ('QSO_DATE', '20261023'),
                                    ('TIME_ON', '1612'), ('STATION_CALLSIGN', 'BI1M305'),
                                    ('MODE', IMPORTED_MODE), ('BAND', '2m'), ('FREQ', '145.5'),
                                    ('MY_CITY', 'Synthetic city'), ('QTH', 'Synthetic park'),
                                    ('APP_M305_MODE_ID', 'M305-MODE-01'),
                                    ('QSL_SENT', 'N'), ('QSL_RCVD', 'Y')]])
        payload, content_type = shared.importing.multipart(raw, 'm305-import-only-mode.adi')
        saved['import'] = call('POST', shared.base() + '/imports', payload, owner, (200, 201),
                               'upload isolated C4FM source', content_type)
        shared.save()
    task = call('GET', shared.base() + '/imports/' + saved['import']['id'], user=owner,
                label='read C4FM source import progress')
    if task['state'] == 'DRAFT':
        shared.importing.preview(owner, first['callsignId'], task, 'M305 MODE')
        shared.importing.confirm(owner, first['callsignId'], task, 'M305 MODE',
                                 library='M305 import-only mode', id_field='APP_M305_MODE_ID')
    done = shared.importing.wait_task(owner, shared.base() + '/imports/' + task['id'], 'C4FM import')
    entries = imported_receipt(owner)
    check(done['counts'].get('IMPORTED') == 1 and len(entries) == 1
          and entries[0]['state'] == 'IMPORTED', 'real ADI import accepts one C4FM record')
    saved['historical'] = {'qsoId': entries[0]['qsoId']}
    shared.save()
    qso = shared.get_qso(owner, 'historical')
    check(qso['mode'] == IMPORTED_MODE and qso['importOrigin'] is not None,
          'imported QSO retains C4FM and actual import provenance')
    card = shared.create_once('historicalCard', shared.base() + '/cards',
                              {'batchId': batch['batchId'], 'qsoIds': [qso['qsoId']]}, owner)
    check(card['qsoSnapshots'][0]['mode'] == IMPORTED_MODE,
          'card creation copies existing imported C4FM into independent snapshot')
    check('historicalSource' not in card['qsoSnapshots'][0], 'MODE API has no withdrawn source flag')
    saved['initial'] = snapshot(owner)
    check(saved['initial']['stock']['occupied'] == 1 and saved['initial']['stock']['available'] == 2,
          'MODE fixture reserves exactly one stock item')
    saved['phase'] = 1
    shared.save()


def edit_sequence(owner, kind, phase):
    saved = shared.SAVED
    is_card = kind == 'Card'
    shared.STEP = kind + ' import-only MODE preservation and replacement'
    read_current = (lambda: shared.get_card(owner, 'historicalCard')) if is_card \
        else (lambda: shared.get_qso(owner, 'historical'))
    read_other = (lambda: shared.get_qso(owner, 'historical')) if is_card \
        else (lambda: shared.get_card(owner, 'historicalCard'))
    other_before = read_other()
    # Persist this stage's starting objects before any mutation. Resume can
    # continue after a successful request whose phase checkpoint was not saved.
    key = kind + 'Before'
    if key not in saved:
        saved[key] = read_current()
        shared.save()
    original = saved[key]
    original_facts = original['qsoSnapshots'][0] if is_card else original
    check(original_facts['mode'] == IMPORTED_MODE, kind + ' stage starts with existing imported C4FM')

    def facts(value):
        return value['qsoSnapshots'][0] if is_card else value

    def edit(mode, changes=None, confirmation=None, statuses=(200,), label='edit mode'):
        current = read_current()
        body = shared.edit_body({**facts(current), 'version': current['version']},
                                mode=mode, **(changes or {}))
        if confirmation is not None:
            body['confirmIncomplete'] = confirmation
        path = shared.base() + ('/cards/' + current['cardId'] if is_card else '/qsos/' + current['qsoId'])
        result = call('PUT', path, body, owner, statuses, kind + ' ' + label)
        if statuses == (400,):
            check(read_current() == current, kind + ' rejected MODE leaves full object and version unchanged')
        check(read_other() == other_before, kind + ' MODE action leaves independent related object unchanged')
        check(shared.stock(owner) == saved['initial']['stock'], kind + ' MODE action preserves exact inventory')
        return result

    # Each accepted transition has its own persisted checkpoint. Rejection
    # cases are safe to repeat; accepted steps resume from current versions.
    progress = saved.get(kind + 'Step', 0)
    if progress < 1:
        changed = edit(IMPORTED_MODE, {'qth': kind + ' corrected park'}, label='retains C4FM while correcting other fact')
        check(facts(changed)['mode'] == IMPORTED_MODE and facts(changed)['qth'] == kind + ' corrected park',
              kind + ' preserves its existing C4FM when editing other content')
        saved[kind + 'Step'] = 1
        shared.save()
    if saved[kind + 'Step'] < 2:
        for confirmation in (None, True):
            edit(OTHER_OLD_MODE, confirmation=confirmation, statuses=(400,),
                 label='cannot replace existing C4FM with different import-only DSTAR')
        changed = edit(CURRENT_MODE, label='changes existing C4FM to official FM')
        check(facts(changed)['mode'] == CURRENT_MODE, kind + ' may replace legacy MODE with official FM')
        saved[kind + 'Step'] = 2
        shared.save()
    if saved[kind + 'Step'] < 3:
        for mode in (IMPORTED_MODE, OTHER_OLD_MODE):
            for confirmation in (None, True):
                edit(mode, confirmation=confirmation, statuses=(400,),
                     label='cannot newly fill import-only MODE from official value')
        edit(None, statuses=(400,), label='cannot clear MODE without incomplete confirmation')
        changed = edit(None, confirmation=True, label='explicitly confirms clearing MODE')
        check(facts(changed)['mode'] is None, kind + ' explicit confirmation preserves unknown MODE')
        saved[kind + 'Step'] = 3
        shared.save()
    if saved[kind + 'Step'] < 4:
        for mode in (IMPORTED_MODE, OTHER_OLD_MODE):
            for confirmation in (None, True):
                edit(mode, confirmation=confirmation, statuses=(400,),
                     label='cannot newly fill import-only MODE from unknown value')
        changed = edit(CURRENT_MODE, label='fills official FM from unknown MODE')
        check(facts(changed)['mode'] == CURRENT_MODE, kind + ' may fill official MODE after clearing')
        saved[kind + 'Step'] = 4
        shared.save()
    current = read_current()
    if is_card:
        stable = ('cardId', 'callsignId', 'cardDesignId', 'batchId', 'designName', 'stage', 'released',
                  'deleted', 'currentQsoIds', 'createdBy', 'createdAt', 'production', 'returnHistory', 'image')
        check(all(current.get(name) == original.get(name) for name in stable),
              'card MODE changes preserve source linkage, creation and workflow metadata')
        check(all(facts(current).get(name) == original_facts.get(name)
                  for name in ('qsoId', 'activityId', 'activityName')),
              'card MODE changes preserve original QSO and activity identity')
    else:
        stable = ('qsoId', 'callsignId', 'activityId', 'importOrigin', 'createdBy', 'createdAt', 'deleted')
        check(all(current.get(name) == original.get(name) for name in stable),
              'QSO MODE changes preserve import origin, identity and creation metadata')
    check(source(owner) == saved['initial']['sources'], kind + ' edits do not rewrite retained source values or origins')
    check(imported_receipt(owner) == saved['initial']['importEntries'],
          kind + ' edits preserve original import mapping and per-record receipt')
    saved['phase'] = phase
    shared.save()


def smoke(owner, resume):
    if FIXTURE.exists():
        shared.SAVED = shared.read(FIXTURE)
        assert shared.SAVED['base'] == shared.BASE and not shared.SAVED['complete']
        assert resume, 'partial MODE fixture exists; use smoke --resume after reviewing failure'
    else:
        assert not resume, 'no partial MODE fixture to resume'
        shared.SAVED = {'base': shared.BASE, 'packageVersion': VERSION,
                        'complete': False, 'phase': 0, 'requests': {}}
        shared.save()
    saved = shared.SAVED
    if saved['phase'] < 1:
        prepare(owner)
    for kind, phase in (('QSO', 2), ('Card', 3)):
        if saved['phase'] < phase:
            edit_sequence(owner, kind, phase)
    if saved['phase'] < 4:
        shared.STEP = 'NEW QSO rejects import-only MODE and final MODE state freezes'
        before = snapshot(owner)
        listed = call('GET', shared.base() + '/qsos?page=1&size=20', user=owner,
                      label='count MODE fixture QSOs before rejected NEW requests')
        for mode in (IMPORTED_MODE, OTHER_OLD_MODE):
            body = shared.edit_body(saved['initial']['qso'], mode=mode, confirmIncomplete=True)
            body.pop('version')
            body.update({'activityId': saved['instance']['defaultActivity']['activityId'],
                         'requestId': shared.request_id('invalidNew-' + mode)})
            call('POST', shared.base() + '/qsos', body, owner, (400,),
                 'NEW rejects import-only ' + mode + ' even with incomplete confirmation')
        check(call('GET', shared.base() + '/qsos?page=1&size=20', user=owner,
                   label='count MODE fixture QSOs after rejected NEW requests') == listed,
              'rejected import-only NEW requests create no records')
        check(snapshot(owner) == before, 'rejected import-only NEW requests preserve all frozen business objects')
        saved['snapshot'] = before
        saved['complete'] = True
        saved['phase'] = 4
        shared.save()
        check(True, 'MODE fixture frozen for actual ordinary-package restart readback')


def readback(owner):
    shared.STEP = 'read frozen MODE fixture after actual ordinary-package restart'
    shared.SAVED = shared.read(FIXTURE)
    assert shared.SAVED['base'] == shared.BASE and shared.SAVED['complete']
    assert shared.SAVED['packageVersion'] == VERSION
    actual = snapshot(owner)
    for name, expected in shared.SAVED['snapshot'].items():
        check(actual[name] == expected, 'actual restart preserves frozen MODE ' + name)
    check(actual['qso']['mode'] == actual['card']['qsoSnapshots'][0]['mode'] == CURRENT_MODE,
          'final independently edited QSO and card retain official FM after restart')


def main():
    sys.stdout.reconfigure(encoding='utf-8')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=('smoke', 'readback'))
    parser.add_argument('--resume', action='store_true', help='resume only the incomplete MODE smoke fixture')
    args = parser.parse_args()
    passed = False
    try:
        assert args.mode == 'smoke' or not args.resume, '--resume applies only to smoke'
        state = shared.read(shared.STATE)
        users = shared.read(shared.ROOT / '.dev/m2-03-fixture.json')
        assert state['base'] == users['base'] == shared.BASE == 'http://127.0.0.1:8091'
        deployed_version(state['admin'])
        if args.mode == 'smoke':
            smoke(users['users']['owner'], args.resume)
        else:
            readback(users['users']['owner'])
        passed = True
    except Exception as error:
        if shared.SAVED is not None and not shared.SAVED.get('complete'):
            shared.SAVED['failure'] = {'step': shared.STEP, 'type': type(error).__name__, 'message': str(error)}
            shared.save()
        print('FAIL:', args.mode, type(error).__name__, '(private details stay in MODE fixture)', flush=True)
    finally:
        now = datetime.now(timezone.utc)
        report = {'target': 'isolated Halo 8091', 'packageVersion': VERSION, 'recordedAt': now.isoformat(),
                  'mode': args.mode, 'step': shared.STEP, 'passed': passed,
                  'checkCount': len(shared.CHECKS), 'passedCheckCount': sum(x['passed'] for x in shared.CHECKS),
                  'checks': shared.CHECKS}
        path = shared.ROOT / f'docs/delivery/evidence/m3-05-mode-http-{args.mode}.json'
        if path.exists():
            path = path.with_name(path.stem + '-' + now.strftime('%Y%m%dT%H%M%S%fZ') + '.json')
        shared.write_json(path, report)
    if not passed:
        raise SystemExit(1)


if __name__ == '__main__':
    main()
