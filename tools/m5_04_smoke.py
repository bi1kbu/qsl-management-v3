"""M5-04 isolated HTTP checks and immutable actual-restart readback.

Usage: python tools/m5_04_smoke.py smoke --run <new-lowercase-tag>
       python tools/m5_04_smoke.py readback --run <same-tag>
Every smoke owns fresh BI1M504 instances. Existing runs are never resumed.
Deployments and actual process restarts are coordinated separately.
"""

import argparse
import sys
from urllib.parse import urlencode
import uuid

from m0_smoke import API, STORE
from m5_04_support import Fixture


IDS = {'carddesigns': 'cardDesignId', 'cardbatches': 'batchId', 'cards': 'cardId',
       'qsos': 'qsoId', 'received-items': 'id', 'eyeball-exchanges': 'id'}


def token():
    return str(uuid.uuid4())


def create(f, resource, user=None, **body):
    value = f.call('POST', f.path(resource), {'requestId': token(), **body}, user,
                   (201,), 'create dedicated M504 ' + resource)
    f.remember(resource, value[IDS[resource]])
    return value


def get(f, resource, object_id, user=None):
    return f.call('GET', f.path(resource, object_id), user=user, label='read M504 ' + resource)


def receipt(f, kind='QSL', call='BG4M504/P', user=None):
    return create(f, 'received-items', user, fields={'kind': kind, 'call': call, 'receivedDate': '2026-10-28',
                  'name': '纪念物M504' if kind == 'OTHER' else None, 'note': '独立来物M504'}, images=[])


def qso(f, minute='01', call='BG4M504/P'):
    return create(f, 'qsos', activityId=f.saved['instances'][0]['defaultActivity']['activityId'],
                  qsoDate='2026-10-28', timeOn='10:' + minute, stationCallsign='BI1M504', call=call,
                  mode='SSB', band='20m', freq='14.250', myCity='M504', qth='M504')


def card(f, *qsos):
    return create(f, 'cards', batchId=f.saved['batch']['batchId'], qsoIds=[value['qsoId'] for value in qsos])


def action(f, value, name, user=None, statuses=(200,)):
    return f.call('POST', f.path('cards', value['cardId']) + '/' + name,
                  {'version': value['version']}, user, statuses, 'card lifecycle action ' + name)


def grant(f, level, current=None):
    if current is None:
        return f.call('POST', f.path('grants'), {'requestId': token(), 'username': f.operator['name'],
                      'p01': 'READ', 'p02': 'READ', 'p03': level}, statuses=(201,), label='grant dedicated M504 P03')
    return f.call('PUT', f.path('grants', current['grantId']), {
        **{key: current[key] for key in ('version', 'active', 'p01', 'p02')}, 'p03': level},
        label='change dedicated M504 P03 to ' + level)


def link_command(item, value, reason=None):
    return {'requestId': token(), 'cardId': value['cardId'], 'cardVersion': value['version'],
            'receivedVersion': item['version'], 'reason': reason}


def link(f, item, value, user=None, reason=None, command=None, statuses=(200,)):
    return f.call('POST', f.path('received-items', item['id']) + '/card-links',
                  command or link_command(item, value, reason), user, statuses, 'link one physical item to existing Card')


def unlink(f, item, value, user=None, reason='人工核对解除M504', command=None, statuses=(200,)):
    return f.call('POST', f.path('received-items', item['id']) + '/card-links/' + value['cardId'] + '/unlink',
                  command or {'requestId': token(), 'cardVersion': value['version'], 'reason': reason},
                  user, statuses, 'unlink current physical-item relationship')


def stock(f, expected):
    value = get(f, 'cardbatches', f.saved['batch']['batchId'])
    f.check(value['occupied'] == expected and value['available'] == value['initialAvailable'] - expected
            and value['occupied'] == value['qslOccupied'] + value['onlineEyeballOccupied'] + value['offlineEyeballOccupied']
            and not value['anomaly'], 'stock counts physical unreleased Cards exactly once')
    return value


def setup(f):
    f.step = 'dedicated instances and independent physical inventory'
    f.create_instance()
    f.create_instance()
    design = create(f, 'carddesigns', name='M504 mixed reply', purpose='BOTH', qsoCapacity=2,
                    enabled=True, designVersion='1')
    batch = create(f, 'cardbatches', cardDesignId=design['cardDesignId'], name='M504 independent stock',
                   totalQuantity=40, initialAvailable=40, enabled=True)
    f.saved['design'], f.saved['batch'] = design, batch
    foreign_design = f.call('POST', f.path('carddesigns', index=1), {'requestId': token(), 'name': 'M504 foreign scope',
                            'purpose': 'QSL', 'qsoCapacity': 1, 'enabled': True}, statuses=(201,),
                            label='create Card design in another owned isolated instance')
    foreign_batch = f.call('POST', f.path('cardbatches', index=1), {'requestId': token(),
                           'cardDesignId': foreign_design['cardDesignId'], 'name': 'M504 foreign stock',
                           'totalQuantity': 2, 'initialAvailable': 2}, statuses=(201,), label='create foreign-scope stock')
    foreign_qso = f.call('POST', f.path('qsos', index=1), {'requestId': token(),
                         'activityId': f.saved['instances'][1]['defaultActivity']['activityId'],
                         'qsoDate': '2026-10-28', 'timeOn': '10:00', 'stationCallsign': 'BI1M504', 'call': 'BG4M504/P',
                         'mode': 'SSB', 'band': '20m', 'myCity': 'M504 foreign', 'qth': 'M504 foreign'}, statuses=(201,),
                         label='create real QSO in another owned isolated instance')
    foreign_card = f.call('POST', f.path('cards', index=1), {'requestId': token(), 'batchId': foreign_batch['batchId'],
                          'qsoIds': [foreign_qso['qsoId']]}, statuses=(201,), label='create Card in another owned isolated instance')
    f.saved['foreignCard'] = foreign_card
    f.saved['foreignQso'] = foreign_qso
    for resource, value in (('carddesigns', foreign_design), ('cardbatches', foreign_batch),
                            ('qsos', foreign_qso), ('cards', foreign_card)):
        f.remember(resource, value[IDS[resource]], audit=False, index=1)
    f.save()
    stock(f, 0)


def links(f):
    f.step = 'link authorization, instance ownership and current uniqueness'
    item, second, mismatch = receipt(f), receipt(f), receipt(f, 'OTHER', None)
    first_card, second_card = card(f, qso(f)), card(f, qso(f, '02'))
    f.saved['linkItems'] = [item['id'], second['id'], mismatch['id']]
    f.saved['linkCards'] = [first_card['cardId'], second_card['cardId']]
    f.save()
    candidate_path = f.path('received-items', item['id']) + '/card-candidates'
    link_path = f.path('received-items', item['id']) + '/card-links'
    f.call('GET', candidate_path, user=f.operator, statuses=(403,), label='unshared candidate lookup denied')
    shared = grant(f, 'READ')
    f.call('GET', candidate_path, user=f.operator, label='P03 read can inspect eligible Card candidates')
    candidate = f.call('GET', candidate_path + '?' + urlencode({'type': 'QSL', 'call': ' bg4m504/p ',
                       'cardId': first_card['cardId']}), user=f.operator, label='combine candidate type, call and Card filters')
    f.check(candidate['total'] == 1 and len(candidate['items']) == 1
            and candidate['items'][0]['cardId'] == first_card['cardId']
            and candidate['items'][0]['differences'] == [] and not candidate['items'][0]['reasonRequired']
            and not candidate['items'][0]['managementRequired'], 'matching candidate preserves versions and needs no explanation')
    link(f, item, first_card, f.operator, statuses=(403,))
    shared = grant(f, 'OPERATE', shared)
    f.call('GET', f.path('received-items', item['id'], 1) + '/card-links', statuses=(404,),
           label='received relation cannot cross instance')
    f.call('POST', f.path('received-items', item['id'], 1) + '/card-links',
           link_command(item, first_card), statuses=(404,), label='cross-instance relationship write denied')
    link(f, item, f.saved['foreignCard'], reason='同时有两实例权限仍不得跨实例关联', statuses=(404,))
    f.call('GET', f.path('cards', f.saved['foreignCard']['cardId']) + '/received-links', statuses=(404,),
           label='foreign Card reverse relationships cannot be read through another instance')
    before_stock = stock(f, 2)
    original = link_command(item, first_card)
    result = link(f, item, first_card, f.operator, command=original)
    f.check(result['current'] and result['cardId'] == first_card['cardId'], 'P03 operate establishes initial relationship')
    first_card = get(f, 'cards', first_card['cardId'])
    replay = link(f, item, first_card, f.operator, command=original)
    f.check(replay == result, 'initial link request replay preserves original relationship result')
    link(f, item, second_card, reason='不能同时关联第二张卡', statuses=(409,))
    linked_second = link(f, second, first_card, f.operator)
    f.check(linked_second['current'], 'one Card accepts multiple independent physical receipts')
    first_card = get(f, 'cards', first_card['cardId'])
    f.check(stock(f, 2) == before_stock, 'relationship creation does not alter stock version or occupancy')
    for invalid in ('page=0', 'size=101', 'type=BAD'):
        f.call('GET', candidate_path + '?' + invalid, statuses=(400,), label='invalid candidate filter rejected')
    history = f.call('GET', link_path, user=f.operator, label='read current physical receipt relationship history')
    f.check(history['receivedItemId'] == item['id'] and len(history['items']) == 1
            and history['items'][0]['current'] and history['items'][0]['cardId'] == first_card['cardId'],
            'receipt history identifies its unique current Card without manufacturing QSO confirmation')
    reverse = f.call('GET', f.path('cards', first_card['cardId']) + '/received-links', user=f.operator,
                     label='read one Card reverse receipt relationships')
    f.check(len(reverse['items']) == 2 and all(row['current'] for row in reverse['items'])
            and {row['receivedItemId'] for row in reverse['items']} == {item['id'], second['id']},
            'Card reverse history contains both current physical receipts')
    for target in (f.path('cards', first_card['cardId']) + '/received-links', link_path):
        if target not in f.saved['targets']:
            f.saved['targets'].append(target)
    f.call('GET', f.base() + '/audit?' + urlencode({'objectId': first_card['cardId']}),
           user=f.operator, statuses=(403,), label='P03 shared operation does not grant business audit access')

    f.step = 'difference explanations, controlled corrections and two-step replacement'
    link(f, mismatch, first_card, f.operator, statuses=(400,))
    discrepancy = link(f, mismatch, first_card, f.operator, reason='纪念物与QSL不同，人工确认同一寄件')
    f.check(discrepancy['current'], 'explicit reason allows deliberate missing-call differences')
    first_card = get(f, 'cards', first_card['cardId'])
    different_type = receipt(f, 'EYEBALL')
    link(f, different_type, first_card, f.operator, statuses=(400,))
    f.check(link(f, different_type, first_card, f.operator, reason='眼球来卡关联QSL回卡，已人工核对')['current'],
            'explicit reason allows a deliberate QSL and eyeball type difference')
    first_card = get(f, 'cards', first_card['cardId'])
    different_call = receipt(f, call='JA1M504')
    link(f, different_call, first_card, f.operator, statuses=(400,))
    f.check(link(f, different_call, first_card, f.operator, reason='来卡完整呼号与回卡快照不同，已人工核对')['current'],
            'explicit reason allows a deliberate complete-callsign difference')
    first_card = get(f, 'cards', first_card['cardId'])
    edited_fields = {**item['fields'], 'call': 'JA1CHANGED'}
    f.call('PUT', f.path('received-items', item['id']), {'version': item['version'], 'fields': edited_fields,
           'images': []}, statuses=(409,), label='linked receipt call correction requires unlink first')
    f.call('PUT', f.path('received-items', item['id']), {'version': item['version'],
           'fields': {**item['fields'], 'kind': 'EYEBALL'}, 'images': []}, statuses=(409,),
           label='linked receipt kind correction requires unlink first')
    item = f.call('PUT', f.path('received-items', item['id']), {'version': item['version'],
                  'fields': {**item['fields'], 'note': '关联后备注仍可更正'}, 'images': []},
                  label='unrelated receipt facts remain editable while linked')
    snapshot = first_card['qsoSnapshots'][0]
    body = {key: value for key, value in snapshot.items() if key not in ('qsoId', 'activityId', 'activityName')}
    f.call('PUT', f.path('cards', first_card['cardId']) + '/qsos/' + snapshot['qsoId'],
           {**body, 'version': first_card['version'], 'call': 'JA1CHANGED', 'callSubject': 'JA1CHANGED'}, statuses=(409,),
           label='linked Card snapshot call correction requires unlink first')
    unlink(f, item, first_card, f.operator, statuses=(403,))
    shared = grant(f, 'MANAGE', shared)
    unlink_command = {'requestId': token(), 'cardVersion': first_card['version'], 'reason': '人工纠错后重选卡'}
    result = unlink(f, item, first_card, f.operator, command=unlink_command)
    f.check(not result['current'], 'P03 management explicitly ends the old current relationship')
    first_card = get(f, 'cards', first_card['cardId'])
    f.check(unlink(f, item, first_card, f.operator, command=unlink_command) == result,
            'unlink replay preserves original release identity and Card version')
    shared = grant(f, 'OPERATE', shared)
    link(f, item, second_card, f.operator, reason='人工解除后的纠错仍须管理权限', statuses=(403,))
    shared = grant(f, 'MANAGE', shared)
    changed = link(f, item, second_card, f.operator, reason='两步解除后重新关联')
    f.check(changed['current'], 'later corrected relationship requires explicit management permission')
    old_retry = link(f, item, first_card, f.operator, command=original)
    f.check(not old_retry['current'] and get(f, 'cards', first_card['cardId']) == first_card,
            'old link request cannot revive an explicitly ended relationship')

    f.step = 'soft deletion, release and later association without duplicate physical stock'
    second_card = get(f, 'cards', second_card['cardId'])
    hidden_item = f.call('POST', f.path('received-items', item['id']) + '/soft-delete', {'version': item['version']},
                         label='soft delete linked physical receipt without unlinking')
    f.check(hidden_item['softDeleted'], 'physical receipt soft deletion keeps its fixed identity')
    f.saved['targets'].append(f.path('received-items', item['id']) + '/card-links')
    shared = grant(f, 'OPERATE', shared)
    f.call('GET', f.path('received-items', item['id']) + '/card-links', user=f.operator, statuses=(403,),
           label='relationship read cannot bypass hidden physical receipt permission')
    reverse = f.call('GET', f.path('cards', second_card['cardId']) + '/received-links', user=f.operator,
                     label='Card reverse view applies hidden physical receipt visibility')
    f.check(len(reverse['items']) == 1 and not reverse['items'][0]['viewable']
            and reverse['items'][0]['current']
            and all(value is None for key, value in reverse['items'][0].items() if key not in ('viewable', 'current')),
            'hidden receipt is represented only by an opaque current-link placeholder')
    shared = grant(f, 'MANAGE', shared)
    unlink(f, second, first_card, f.operator, reason='先人工解除，再由管理员核对建立新的当前关系')
    first_card = get(f, 'cards', first_card['cardId'])
    link(f, second, first_card, f.operator, reason='管理员已核对历史人工解除，再次建立当前关系')
    first_card = get(f, 'cards', first_card['cardId'])
    manual_only = receipt(f)
    link(f, manual_only, first_card, f.operator)
    first_card = get(f, 'cards', first_card['cardId'])
    unlink(f, manual_only, first_card, f.operator, reason='已人工解除；以后释放这张旧卡不改变本次纠错性质')
    first_card = get(f, 'cards', first_card['cardId'])
    hidden_card = action(f, first_card, 'soft-delete')
    f.check(not hidden_card['released'], 'Card soft deletion preserves active received relationships')
    unlinked = receipt(f)
    link(f, unlinked, hidden_card, reason='不能新链隐藏卡', statuses=(409,))
    released = action(f, hidden_card, 'release')
    f.check(released['released'], 'release retains physical Card while ending its current associations')
    ended = f.call('GET', f.path('received-items', second['id']) + '/card-links',
                   label='read link history after physical Card release')
    f.check(ended['items'] and all(not row['current'] for row in ended['items'])
            and any(row['released'] for row in ended['items']), 'release clears current links and keeps Card history')
    replacement = card(f, qso(f, '03'))
    shared = grant(f, 'OPERATE', shared)
    link(f, manual_only, replacement, f.operator, reason='旧的已解除卡后来释放也不能绕过管理权限', statuses=(403,))
    later = link(f, second, replacement, f.operator, reason='原卡释放后关联替代卡')
    f.check(later['current'], 'P03 operate may relink after the latest managed current relationship ends by release')
    second_card = get(f, 'cards', second_card['cardId'])
    after_release = link(f, different_type, second_card, f.operator, reason='之前的当前卡已释放，操作员核对类型差异后关联')
    f.check(after_release['current'], 'P03 operate may link again after release without any manual-unlink history')
    link(f, unlinked, released, reason='不能新链已释放卡', statuses=(409,))
    shared = grant(f, 'MANAGE', shared)
    f.saved['occupiedAfterLinks'] = 2
    f.saved['grant'] = shared
    stock(f, 2)
    f.save()


def replies(f):
    f.step = 'QSL reply uses real matching QSO snapshots and one atomic initial relationship'
    item = receipt(f)
    sources = [qso(f, '11'), qso(f, '12')]
    command = {'card': {'requestId': token(), 'batchId': f.saved['batch']['batchId'],
                       'qsoIds': [value['qsoId'] for value in sources]}, 'receivedVersion': item['version'], 'reason': None}
    target = f.path('received-items', item['id']) + '/reply-qsl'
    f.call('POST', target, {**command, 'card': {**command['card'], 'requestId': token(), 'qsoIds': []}},
           statuses=(400,), label='QSL reply cannot invent a QSO when none is selected')
    f.call('POST', target, {**command, 'card': {**command['card'], 'requestId': token(),
           'qsoIds': [f.saved['foreignQso']['qsoId']]}}, statuses=(404,),
           label='QSL reply cannot copy a real QSO from a different instance')
    extra = qso(f, '13')
    f.call('POST', target, {**command, 'card': {**command['card'], 'requestId': token(),
           'qsoIds': [value['qsoId'] for value in sources + [extra]]}}, statuses=(409,),
           label='reply obeys the selected Card design multi-QSO capacity')
    before_qso = f.call('GET', f.path('qsos') + '?size=100', label='count real QSO before reply')
    created = f.call('POST', target, command, f.operator, (201,), 'P03 operation creates one QSL reply from real QSOs')
    f.remember('cards', created['cardId'])
    f.check(created['type'] == 'QSL' and len(created['qsoSnapshots']) == 2
            and set(created['currentQsoIds']) == {value['qsoId'] for value in sources},
            'QSL reply retains the complete real multi-QSO snapshots and ownership')
    history_target = f.path('cards', created['cardId']) + '/received-links'
    history = f.call('GET', history_target, label='read atomic QSL reply source and initial relationship')
    f.check(history['source']['receivedItemId'] == item['id'] and len(history['items']) == 1
            and history['items'][0]['current'] and history['items'][0]['receivedItemId'] == item['id'],
            'reply creation persists physical Card, creation source and initial current link together')
    f.check(f.call('POST', target, command, f.operator, (201,), 'retry original QSL reply request') == created,
            'QSL reply retry creates no duplicate Card or changed version')
    another_source = receipt(f)
    f.call('POST', f.path('received-items', another_source['id']) + '/reply-qsl',
           {**command, 'receivedVersion': another_source['version']}, f.operator, (409,),
           label='reply request identity cannot be reused for a different physical source')
    f.call('POST', f.path('received-items', item['id']) + '/reply-eyeball',
           {'requestId': command['card']['requestId'], 'batchId': f.saved['batch']['batchId'],
            'receivedVersion': item['version'], 'kind': 'ONLINE', 'fields': {'stationCallsign': 'BI1M504',
            'call': 'BG4M504/P', 'exchangeDate': '2026-10-28', 'exchangeTime': '10:11'},
            'occasion': None, 'reason': '不能重用同一请求编号更改回卡类型'}, f.operator, (409,),
           label='reply request identity cannot switch QSL and eyeball creation types')
    f.check(f.call('GET', f.path('qsos') + '?size=100', label='read real QSO after reply') == before_qso,
            'reply creation preserves original QSO facts and creates no synthetic log')
    stock(f, 3)
    conflicting = {**command, 'card': {**command['card'], 'requestId': token()}}
    f.call('POST', target, conflicting, f.operator, (409,), 'another reply cannot occupy the same physical receipt or QSOs')

    f.step = 'creation source remains independent of later manually corrected links'
    unlink(f, item, created, f.operator)
    created = get(f, 'cards', created['cardId'])
    independent = receipt(f)
    link(f, independent, created, f.operator)
    created = get(f, 'cards', created['cardId'])
    history = f.call('GET', history_target, label='read creation source after later manual relationship')
    f.check(history['source']['receivedItemId'] == item['id']
            and {row['receivedItemId'] for row in history['items'] if row['current']} == {independent['id']},
            'original creation source does not become the most recent manually linked physical receipt')
    released = action(f, created, 'release', f.operator)
    f.check(f.call('POST', target, command, f.operator, (201,), 'retry original reply after physical Card release') == released,
            'old reply request returns the released Card and never revives its current links or occupancy')
    f.check(all(not row['current'] for row in f.call('GET', history_target,
            label='read released reply history')['items']), 'released reply retains history with no current relationships')
    stock(f, 2)
    f.saved['targets'].append(history_target)

    f.step = 'P03 operate can create a later reply after the preceding current Card is released'
    release_source = receipt(f)
    release_target = f.path('received-items', release_source['id']) + '/reply-qsl'
    shared = grant(f, 'OPERATE', f.saved['grant'])
    permission_command = {'card': {'requestId': token(), 'batchId': f.saved['batch']['batchId'],
                                  'qsoIds': [extra['qsoId']]},
                          'receivedVersion': release_source['version'], 'reason': None}
    permission_first = f.call('POST', release_target, permission_command, f.operator, (201,),
                              'P03 operate creates initial reply before release-permission check')
    f.remember('cards', permission_first['cardId'])
    permission_first = action(f, permission_first, 'release')
    later_command = {**permission_command, 'card': {**permission_command['card'], 'requestId': token()},
                     'reason': '原实体卡已释放，由操作员继续回卡'}
    permission_later = f.call('POST', release_target, later_command, f.operator, (201,),
                              'P03 operate creates a new explicit reply after the prior Card release')
    f.remember('cards', permission_later['cardId'])
    f.check(permission_later['cardId'] != permission_first['cardId']
            and permission_later['currentQsoIds'] == [extra['qsoId']],
            'release permits a new physical reply while retaining the old released Card identity')
    f.check(f.call('POST', release_target, permission_command, f.operator, (201,),
                   'retry older reply after a later released-source reply') == permission_first,
            'old reply request never steals the current source relationship from the newer reply')
    permission_later = action(f, permission_later, 'release')
    for value in (permission_first, permission_later):
        f.saved['targets'].append(f.path('cards', value['cardId']) + '/received-links')
    f.saved['grant'] = grant(f, 'MANAGE', shared)
    stock(f, 2)

    f.step = 'direct online and offline eyeball replies preserve explicit UTC facts without exchange records'
    exchanges_before = f.call('GET', f.path('eyeball-exchanges') + '?size=100', label='freeze pre-reply exchange registrations')
    activities_before = f.call('GET', f.path('activities') + '?size=100', label='freeze pre-reply activities')
    qsos_before = f.call('GET', f.path('qsos') + '?size=100', label='freeze pre-eyeball-reply QSO')
    eyes = []
    for kind in ('ONLINE', 'OFFLINE'):
        physical = receipt(f, 'EYEBALL')
        value = {'requestId': token(), 'batchId': f.saved['batch']['batchId'],
                 'designVersion': f.saved['design']['version'], 'batchVersion': f.saved['batch']['version'],
                 'receivedVersion': physical['version'], 'kind': kind,
                 'fields': {'stationCallsign': 'BI1M504/P', 'call': 'BG4M504/P', 'exchangeDate': '2026-10-27',
                            'exchangeTime': '13:14:15', 'location': '实际交换地点M504', 'message': '独立回卡留言M504'},
                 'occasion': '实际线下交换场合M504' if kind == 'OFFLINE' else None, 'reason': None}
        endpoint = f.path('received-items', physical['id']) + '/reply-eyeball'
        for field in ('stationCallsign', 'call', 'exchangeDate', 'exchangeTime'):
            invalid = {**value, 'requestId': token(), 'fields': {**value['fields'], field: None}}
            f.call('POST', endpoint, invalid, statuses=(400,), label='eye reply requires actual ' + field)
        if kind == 'OFFLINE':
            f.call('POST', endpoint, {**value, 'requestId': token(), 'occasion': None}, statuses=(400,),
                   label='offline reply requires actual occasion')
        f.call('POST', endpoint, {**value, 'requestId': token(), 'kind': 0}, statuses=(400,),
               label='reply kind rejects numeric coercion')
        eye = f.call('POST', endpoint, value, f.operator, (201,), 'create direct received-source ' + kind + ' reply')
        f.remember('cards', eye['cardId'])
        f.check(eye['type'] == 'EYEBALL_' + kind and eye['eyeball']['exchangeId'] is None
                and eye['currentExchangeId'] is None and eye['qsoSnapshots'] == eye['currentQsoIds'] == []
                and eye['eyeball']['fields'] == value['fields']
                and eye['eyeball']['occasion'] == value['occasion'],
                'direct eye reply preserves actual UTC date/time, calls and kind without fabricated exchange or QSO')
        f.check(f.call('POST', endpoint, value, f.operator, (201,), 'retry direct eye reply creation') == eye,
                'direct eye reply retry preserves Card identity and original snapshots')
        eye = f.call('PUT', f.path('cards', eye['cardId']) + '/eyeball',
                     {'version': eye['version'], 'fields': {**value['fields'], 'message': '独立更正来物回卡卡面M504'},
                      'occasion': value['occasion']}, f.operator, label='correct independent direct-reply eye snapshot')
        f.check(get(f, 'received-items', physical['id']) == physical
                and f.call('POST', endpoint, value, f.operator, (201,), 'retry original reply after Card-face correction') == eye,
                'direct eye snapshot correction preserves source facts and original request returns current Card')
        source_target = f.path('cards', eye['cardId']) + '/received-links'
        original = f.call('GET', source_target, label='inspect direct eye reply creation provenance')
        f.check(original['source']['receivedItemId'] == physical['id'] and len(original['items']) == 1
                and original['items'][0]['current'], 'direct eye reply initial relationship shares its creation write')
        f.saved['targets'].append(source_target)
        if kind == 'OFFLINE':
            f.check(eye['handover']['status'] == 'NOT_HANDED_OVER', 'offline direct reply begins explicitly not handed over')
            eye = f.call('POST', f.path('cards', eye['cardId']) + '/complete',
                         {'version': eye['version'], 'method': 'HANDWRITTEN'}, f.operator,
                         label='complete ordinary offline direct-reply production')
            eye = f.call('POST', f.path('cards', eye['cardId']) + '/handover',
                         {'version': eye['version'], 'status': 'HANDED_OVER', 'date': '2026-10-28', 'time': '14:15'},
                         f.operator, label='record ordinary actual offline direct-reply handover')
            f.check(eye['handover']['status'] == 'HANDED_OVER', 'received-source card uses established offline handover rules')
        eyes.append(eye)
    f.check(f.call('GET', f.path('eyeball-exchanges') + '?size=100', label='read post-reply exchanges') == exchanges_before
            and f.call('GET', f.path('activities') + '?size=100', label='read post-reply activities') == activities_before
            and f.call('GET', f.path('qsos') + '?size=100', label='read post-reply QSO') == qsos_before,
            'direct eyeball replies create no exchange registration, activity or QSO')
    stock(f, 4)
    f.saved['replyCards'] = [released['cardId']] + [value['cardId'] for value in eyes]
    f.saved['releasePermissionReplyCards'] = [permission_first['cardId'], permission_later['cardId']]
    f.save()


def boundaries(f):
    f.step = 'raw Extension protection and blocked-instance recovery boundaries'
    card_id = f.saved['replyCards'][1]
    source = f.call('GET', f.path('cards', card_id) + '/received-links',
                    label='read original online reply source before hiding physical receipt')['source']
    original_source = get(f, 'received-items', source['receivedItemId'])
    f.call('POST', f.path('received-items', original_source['id']) + '/soft-delete',
           {'version': original_source['version']}, label='hide received reply source while retaining Card and history')
    shared = grant(f, 'OPERATE', f.saved['grant'])
    hidden = f.call('GET', f.path('cards', card_id) + '/received-links', user=f.operator,
                    label='read source visibility as P03 operator without hidden-receipt access')
    f.check(not hidden['source']['viewable']
            and all(value is None for key, value in hidden['source'].items() if key != 'viewable')
            and all(not row['viewable'] for row in hidden['items']),
            'creation source and relationship history do not reveal a hidden physical receipt')
    f.saved['grant'] = grant(f, 'MANAGE', shared)
    f.save()
    for method, target in (('POST', STORE + '/cards'), ('PUT', STORE + '/cards/' + card_id)):
        f.call(method, target, {}, statuses=(403,), label='raw Extension cannot bypass received-link invariants')
    physical = receipt(f, 'EYEBALL')
    value = get(f, 'cards', card_id)
    governance = API + '/instance-governance/' + f.saved['scopes'][0]
    current = f.call('GET', governance, user=f.admin, label='read dedicated instance governance')
    f.call('PUT', governance + '/block', {'version': current['version'], 'blocked': True}, f.admin,
           label='block only dedicated M504 fixture instance')
    f.call('GET', f.path('received-items', physical['id']) + '/card-links', statuses=(403,),
           label='blocked instance denies owner relation reads')
    f.call('GET', f.path('cards', card_id) + '/received-links', user=f.admin,
           label='blocked superuser retains source and relation inspection')
    link(f, physical, value, f.admin, reason='封锁中不得关联', statuses=(403,))
    f.call('POST', f.path('received-items', physical['id']) + '/reply-eyeball',
           {'requestId': token(), 'batchId': f.saved['batch']['batchId'], 'receivedVersion': physical['version'],
            'kind': 'ONLINE', 'fields': {'stationCallsign': 'BI1M504', 'call': 'BG4M504/P',
            'exchangeDate': '2026-10-28', 'exchangeTime': '15:16'}, 'occasion': None}, f.admin, (403,),
           label='blocked superuser cannot create a physical reply Card')
    f.call('POST', f.path('cards', card_id) + '/retry-audit', user=f.admin,
           label='blocked superuser may recover existing Card audit')
    current = f.call('GET', governance, user=f.admin, label='reread dedicated blocked instance governance')
    f.call('PUT', governance + '/block', {'version': current['version'], 'blocked': False}, f.admin,
           label='restore only dedicated fixture instance availability')
    f.check(any(row['action'] == 'LINK_RECEIVED' and row['actor'] == f.operator['name']
                for row in f.audits(f.saved['linkCards'][0])),
            'business audit preserves the original operator on manual relationship creation')


def smoke(f):
    setup(f)
    links(f)
    replies(f)
    boundaries(f)
    f.step = 'freeze final link and reply facts for actual-restart readback'
    f.saved['targets'].extend([f.path('received-items') + '?size=100', f.path('received-items') + '?deleted=true',
                               f.path('cards') + '?size=100', f.path('cards/deleted') + '?size=100'])
    f.freeze()


def main():
    sys.stdout.reconfigure(encoding='utf-8')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=('smoke', 'readback'))
    parser.add_argument('--run', required=True)
    args = parser.parse_args()
    fixture = Fixture(args.mode, args.run)
    try:
        smoke(fixture) if args.mode == 'smoke' else fixture.readback()
        passed = all(row['passed'] for row in fixture.checks)
    except Exception as error:
        fixture.finish(False, error)
        raise SystemExit(1)
    fixture.finish(passed)
    raise SystemExit(0 if passed else 1)


if __name__ == '__main__':
    main()
