"""GET-only M3-03 readback of frozen M3-02 and earlier records on Halo 8091.

Run after the ordinary M3-03 package has actually restarted. Existing Halo
cookies are required: this script never logs in, posts, or alters fixtures.
The public report contains check labels and counts, never record contents.
"""

from datetime import datetime, timezone
import hashlib
import http.cookiejar
import sys
from urllib.parse import urlsplit
import urllib.request

from m0_smoke import API, BASE, CONSOLE, NoRedirect, ROOT, STATE, request
from m1_01_smoke import write_json
from m3_02_smoke import BASELINE, FIXTURE, M301_CAPTURE, M301_FIXTURE, SOURCE, digest, preserves, read


REPORT = ROOT / 'docs/delivery/evidence/m3-03-legacy-readback.json'
OLD_ENTRY_KEYS = ('number', 'state', 'qsoId', 'error', 'attemptedAt', 'mapping')
OLD_QSO_KEYS = (
    'qsoId', 'callsignId', 'activityId', 'qsoDate', 'timeOn', 'stationCallsign',
    'call', 'mode', 'band', 'freq', 'myCity', 'myGridsquare', 'qth', 'address',
    'gridsquare', 'createdBy', 'createdAt', 'version', 'updatedBy', 'updatedAt',
    'auditPending', 'callSubject', 'myRig', 'myAntenna', 'myFeedline', 'txPwr',
    'rig', 'antenna', 'feedline', 'rxPwr', 'referencePending', 'referenceWarnings',
    'contactProfileId', 'activityName', 'deleted', 'details', 'importOrigin',
)
CHECKS = []


def check(condition, label):
    CHECKS.append({'check': label, 'passed': bool(condition)})
    if not condition:
        raise AssertionError(label)
    print('PASS:', label, flush=True)


def opener_for(user):
    # m0_smoke.session may POST /login on a stale cookie. Loading its existing
    # cookie jar directly preserves this script's strict GET-only promise.
    cookie_file = ROOT / '.dev' / (user['name'] + '.cookies')
    check(cookie_file.exists(), 'existing Halo cookie for read-only session')
    jar = http.cookiejar.LWPCookieJar(str(cookie_file))
    jar.load(ignore_discard=True, ignore_expires=False)
    opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(jar), NoRedirect())
    status, principal = request('GET', CONSOLE + '/users/-', opener=opener)
    check(status == 200 and isinstance(principal, dict)
          and principal.get('user', {}).get('metadata', {}).get('name') == user['name'],
          'existing Halo session is authenticated')
    return opener


def get(path, opener, label):
    status, result = request('GET', path, opener=opener)
    CHECKS.append({'check': label, 'status': status, 'passed': status == 200})
    if status != 200:
        raise AssertionError(label + ': unexpected HTTP status ' + str(status))
    return result


def get_original_bytes(permalink, opener, label):
    parsed = urlsplit(permalink)
    if parsed.scheme or parsed.netloc:
        check(parsed.scheme in ('http', 'https') and parsed.hostname in ('localhost', '127.0.0.1')
              and parsed.port == 8091, label + ' permalink stays on isolated Halo')
    else:
        check(permalink.startswith('/') and not permalink.startswith('//'),
              label + ' permalink is rooted')
    path = parsed.path + (('?' + parsed.query) if parsed.query else '')
    req = urllib.request.Request(BASE + path, method='GET')
    with opener.open(req, timeout=30) as response:
        check(response.status == 200, label + ' source bytes remain readable')
        return response.read()


def old_fields(value, keys, label):
    check(isinstance(value, dict) and all(key in value for key in keys),
          label + ' contains every M3-02 field')
    return {key: value[key] for key in keys}


def legacy_get_snapshot(admin_opener):
    # m2_05_smoke.legacy_snapshot includes one POST /receipt/view. Its GET
    # portion is reproduced here, using the same frozen fixture IDs.
    current = read(ROOT / '.dev/m2-04-fixture.json')
    old = read(ROOT / '.dev/m2-02-fixture.json')
    base = API + '/instances/' + current['instanceId']
    old_base = API + '/instances/' + old['instanceId']
    return {
        'instance': get(base, admin_opener, 'read legacy instance'),
        'activity': get(base + '/activities/' + current['activityId'], admin_opener, 'read legacy activity'),
        'qso': get(base + '/qsos/' + current['qsoId'], admin_opener, 'read legacy QSO'),
        'card': get(base + '/cards/' + current['cardId'], admin_opener, 'read legacy card'),
        'bureau': get(API + '/bureaus/' + current['bureauId'], admin_opener, 'read legacy bureau'),
        'oldQso': get(old_base + '/qsos/' + old['qsoId'], admin_opener, 'read old QSO'),
        'oldParcel': get(old_base + '/parcels/' + old['parcelId'], admin_opener, 'read old parcel'),
        'oldCard': get(old_base + '/cards/' + old['cardId'] + '/status', admin_opener, 'read old card'),
    }


def verify_legacy(admin_opener, baseline):
    expected = baseline['legacy']
    actual = legacy_get_snapshot(admin_opener)
    for label, value in actual.items():
        check(preserves(expected[label], value), 'frozen legacy ' + label + ' fields and lists unchanged')
    check(read(M301_FIXTURE) == baseline['m301Fixture']
          and read(M301_CAPTURE) == baseline['m301Capture'],
          'frozen M3-01 fixture and capture files unchanged')
    fixture = baseline['m301Fixture']
    base = API + '/instances/' + fixture['instanceId']
    qso = get(base + '/qsos/' + fixture['qsoId'], admin_opener, 'read preserved M3-01 QSO')
    confirmed = get(base + '/qsos/' + fixture['confirmed']['qsoId'], admin_opener,
                    'read preserved M3-01 confirmed QSO')
    activity = get(base + '/activities/' + fixture['activity']['id'], admin_opener,
                   'read preserved M3-01 activity')
    check(preserves(fixture['final'], qso) and preserves(fixture['confirmed'], confirmed)
          and preserves(fixture['activity'], activity), 'M3-01 QSO and activity fields unchanged')


def verify_batches(owner_opener, fixture):
    base = API + '/instances/' + fixture['instanceId'] + '/imports'
    expected_states = fixture['restartState']
    check(set(fixture['batches']) == set(expected_states) - {'qsos'},
          'frozen M3-02 batch labels consistent')
    listed_ids = []
    page_number = 1
    while True:
        listing = get(base + '?page=' + str(page_number) + '&size=100', owner_opener,
                      'read import batch list page ' + str(page_number))
        listed_ids.extend(item['id'] for item in listing['items'])
        if len(listed_ids) >= listing['total']:
            break
        check(listing['items'] and page_number < 100, 'import batch list pagination progresses')
        page_number += 1
    check(len(listed_ids) == len(set(listed_ids)) == listing['total'],
          'import batch list has no duplicate or missing pages')
    check(all(listed_ids.count(batch_id) == 1 for batch_id in fixture['batches'].values()),
          'all frozen M3-02 batches remain in instance list exactly once')
    for label, batch_id in fixture['batches'].items():
        expected = expected_states[label]
        batch = get(base + '/' + batch_id, owner_opener, 'read frozen batch ' + label)
        for field in ('id', 'version', 'state', 'total', 'sha256'):
            check(batch.get(field) == expected[field], 'batch ' + label + ' ' + field + ' unchanged')
        counts = batch.get('counts')
        check(isinstance(counts, dict) and all(counts.get(key) == value
              for key, value in expected['counts'].items()), 'batch ' + label + ' old counts unchanged')
        check(all(value == 0 for key, value in counts.items() if key not in expected['counts']),
              'batch ' + label + ' new count states remain zero')
        page = get(base + '/' + batch_id + '/entries?page=1&size=100', owner_opener,
                   'read frozen entries ' + label)
        items = page.get('items')
        check(isinstance(items, list) and page.get('total') == len(items) == expected['total'],
              'batch ' + label + ' complete entry list unchanged')
        # The old entry DTO omitted null properties such as error. Preserve
        # that omission when hashing its original JSON representation.
        old_entries = [{key: entry[key] for key in OLD_ENTRY_KEYS if key in entry}
                       for entry in items]
        check(digest(old_entries) == expected['entriesHash'],
              'batch ' + label + ' old entry fields and raw source lists unchanged')


def verify_qsos(owner_opener, fixture):
    base = API + '/instances/' + fixture['instanceId'] + '/qsos/'
    expected_states = fixture['restartState']['qsos']
    check(set(fixture['qsoIds']) == set(expected_states), 'frozen M3-02 QSO labels consistent')
    for label, qso_id in fixture['qsoIds'].items():
        expected = expected_states[label]
        qso = get(base + qso_id, owner_opener, 'read frozen QSO ' + label)
        for field, qso_field in (('id', 'qsoId'), ('callsignId', 'callsignId'),
                                 ('version', 'version'), ('activityId', 'activityId')):
            check(qso.get(qso_field) == expected[field], 'QSO ' + label + ' ' + field + ' unchanged')
        check(digest(old_fields(qso, OLD_QSO_KEYS, 'QSO ' + label)) == expected['fieldsHash'],
              'QSO ' + label + ' complete old fields and lists unchanged')
        check(digest(qso['importOrigin']) == expected['originHash'],
              'QSO ' + label + ' immutable raw origin unchanged')


def verify_originals(owner_opener, fixture):
    base = API + '/instances/' + fixture['instanceId'] + '/imports/'
    for label, expected in fixture['originals'].items():
        actual = get(base + fixture['batches'][label] + '/original', owner_opener,
                     'read original metadata ' + label)
        if fixture['batches'][label] == fixture['deletedOriginal']:
            check(not actual['attachmentExists'] and not actual['fileExists'],
                  'removed original ' + label + ' stays removed')
            continue
        check(actual['attachmentExists'] == expected['attachmentExists']
              and actual['fileExists'] == expected['fileExists']
              and actual['fileSize'] == expected['fileSize'],
              'original ' + label + ' metadata unchanged')
        permalink = actual.get('permalink')
        check(isinstance(permalink, str) and permalink, 'original ' + label + ' permalink exists')
        raw = get_original_bytes(permalink, owner_opener, 'original ' + label)
        check(len(raw) == expected['fileSize'] and hashlib.sha256(raw).hexdigest() == expected['sha256'],
              'original ' + label + ' bytes unchanged')


def main():
    sys.stdout.reconfigure(encoding='utf-8')
    passed = False
    failed_check = None
    try:
        state, source, fixture, baseline = read(STATE), read(SOURCE), read(FIXTURE), read(BASELINE)
        check(state['base'] == source['base'] == BASE == 'http://127.0.0.1:8091',
              'isolated Halo 8091 target')
        check(fixture['complete'] and fixture['base'] == 'isolated Halo 8091',
              'frozen M3-02 fixture is complete')
        admin_opener = opener_for(state['admin'])
        owner_opener = opener_for(source['users']['owner'])
        verify_batches(owner_opener, fixture)
        verify_qsos(owner_opener, fixture)
        verify_originals(owner_opener, fixture)
        verify_legacy(admin_opener, baseline)
        passed = True
    except Exception as error:
        failed_check = CHECKS[-1]['check'] if CHECKS and not CHECKS[-1]['passed'] else type(error).__name__
        print('FAIL:', failed_check, flush=True)
    finally:
        write_json(REPORT, {
            'target': 'isolated Halo 8091',
            'recordedAt': datetime.now(timezone.utc).isoformat(),
            'passed': passed,
            'httpMethods': ['GET'],
            'checks': CHECKS,
            'failedCheck': failed_check,
            'excluded': ['public receipt view: POST-only endpoint; frozen M3-01 capture file checked locally'],
        })
    if not passed:
        raise SystemExit(1)


if __name__ == '__main__':
    main()
