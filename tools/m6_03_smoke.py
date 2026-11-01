"""M6-03 HTTP checks on fresh isolated 8091 fixtures; credentials and capabilities stay in .dev."""
import argparse
from datetime import datetime, timezone
import sys

from m0_smoke import API, ROOT
from m5_03_smoke import write_json
from m6_01_smoke import (Fixture as BaseFixture, PUBLIC, X, Y, token, ref, group, command,
                        create_parcel, add, dispatch, receipt, grant, pool)


class Fixture(BaseFixture):
    def finish(self, passed, error=None):
        if error:
            self.checks.append({'check': self.step, 'passed': False, 'errorType': type(error).__name__})
            if self.mode == 'smoke':
                self.saved['failure'] = {'step': self.step, 'type': type(error).__name__, 'message': str(error)}
                self.save()
        stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
        write_json(ROOT / '.dev' / f'm6-03-{self.run}-{self.mode}-{stamp}.json', {'passed': passed, 'trace': self.trace})
        write_json(ROOT / 'docs/delivery/evidence' / f'm6-03-http-{self.mode}-{self.run}-{stamp}.json', {
            'passed': passed, 'mode': self.mode, 'checkCount': len(self.checks),
            'passedCheckCount': sum(row['passed'] for row in self.checks), 'checks': self.checks})
        print('M603', self.mode, 'PASS' if passed else 'FAIL', len(self.checks), self.step, flush=True)


def card_action(f, card, action, body=None, statuses=(200,), user=None):
    index = f.saved['scopes'].index(card['callsignId'])
    return f.call('POST', f.path('cards', card['cardId'], index) + '/' + action,
                  {'version': card['version'], **(body or {})}, statuses, 'Card ' + action, user=user)


def movement(f, parcel, card, action='recall-card', site=False, user=None, statuses=(200,), body=None):
    return f.call('POST', f.path('parcels', parcel['parcelId'], site=site) + '/' + action,
                  body or {'requestId': token(), 'version': parcel['version'], **ref(card), 'note': 'M603实际取回'},
                  statuses, 'Parcel ' + action, user=user)


def public(f, row, confirm=False):
    value = f.call('POST', PUBLIC + ('/confirm' if confirm else '/view'),
                   {**row['body'], **({'acknowledgement': 'ALL_RECEIVED'} if confirm else {})},
                   public=True, label='original group confirms independently' if confirm else 'read isolated public receipt')
    f.check(set(value) == {'senderCallsign', 'recipientCallsign', 'cards', 'confirmedAt', 'hasSubsequentShipment'},
            'public response excludes contact data, notes, other groups and successor identifiers')
    return value


def unchanged_stock(f, before, index=0):
    after = f.get('cardbatches', before['batchId'], index)
    f.check(after['available'] == before['available'] and after['occupied'] == before['occupied'],
            'physical movement or void preserves consumed inventory')


def smoke(f, version):
    f.saved['suite'], f.saved['pluginVersion'] = 'M6-03', version
    a, b, eye_a, eye_b, direct_eye = pool(f)
    f.step = 'partial recall, repacking and late old confirmation'
    original = dispatch(f, create_parcel(f, command([group(f, 0, X, a[:2])])))
    old_link = receipt(f, original, original['groups'][0])
    stock = f.get('cardbatches', f.saved['batches'][0]['batchId'])
    recalled = movement(f, original, a[0])
    f.check(recalled['groups'] == original['groups'] and recalled['dispatch'] == original['dispatch'],
            'recall keeps frozen original members and dispatch')
    f.compare(f.get('cards', a[0]['cardId']), a[0], 'recall leaves the complete physical Card unchanged')
    next_parcel = create_parcel(f, command([group(f, 0, X, [a[0]])]))
    next_parcel = add(f, next_parcel, [group(f, 0, X, [a[3]])])
    f.check(len(next_parcel['resendOrigins']) == 1, 'only the original physical Card has a resend origin')
    late_receipt = public(f, old_link, True)
    f.check(late_receipt['hasSubsequentShipment'] and len(late_receipt['cards']) == 2,
            'old link retains its original whole group and indicates later arrangements')
    next_parcel = movement(f, next_parcel, a[0], 'remove-card')
    movement(f, recalled, a[0], 'cancel-recall', statuses=(409,), body={
        'requestId': token(), 'version': f.get('parcels', original['parcelId'])['version'],
        'recallId': recalled['recalls'][0]['requestId'], 'reason': '曾重新入包，即使已移出也不能撤销'})
    next_parcel = add(f, next_parcel, [group(f, 0, X, [a[0]])])
    next_parcel = dispatch(f, next_parcel)
    new_link = receipt(f, next_parcel, next_parcel['groups'][0])
    f.check(public(f, new_link)['confirmedAt'] is None, 'old receipt never confirms the new parcel')
    new_receipt = public(f, new_link, True)
    f.check(new_receipt['confirmedAt'] != late_receipt['confirmedAt'], 'resend keeps an independent confirmation time')
    unchanged_stock(f, stock)
    history = f.call('GET', f.path('cards', a[0]['cardId']) + '/delivery', label='read original-card parcel history')
    f.check(len(history['history']) == 2, 'both complete parcel histories remain addressable')

    f.step = 'confirmed postal Card void and replacement from the original QSO'
    old_parcel = f.get('parcels', next_parcel['parcelId'])
    voided = card_action(f, a[0], 'void', {'reason': '对方确认收到后报告污损，重新制作'})
    f.check(voided['voiding'] and not voided['released'] and not voided['currentQsoIds'],
            'void retains physical consumption and ends current QSO ownership')
    f.compare(f.get('parcels', next_parcel['parcelId']), old_parcel, 'void does not modify dispatched parcel or receipt')
    f.compare(public(f, new_link), new_receipt, 'void preserves the exact original public receipt')
    f.compare(voided['qsoSnapshots'], a[0]['qsoSnapshots'], 'void preserves printed content and historical source')
    unchanged_stock(f, stock)
    replacement = f.create('cards', batchId=a[0]['batchId'], qsoIds=[a[0]['qsoSnapshots'][0]['qsoId']])
    after = f.get('cardbatches', stock['batchId'])
    f.check(after['available'] == stock['available'] - 1 and after['occupied'] == stock['occupied'] + 1,
            'replacement is a new physical Card and consumes one additional unit')
    card_action(f, voided, 'release', statuses=(409,))
    card_action(f, replacement, 'void', {'reason': '未制作不可作废'}, statuses=(409,))

    f.step = 'mixed confirmed-card void uses only the owning instance management permission'
    mixed = dispatch(f, create_parcel(f, command([group(f, 0, Y, [a[2]]), group(f, 1, X, [b[0]])]), site=True), site=True)
    link_a = receipt(f, mixed, mixed['groups'][0], site=True)
    link_b = receipt(f, mixed, mixed['groups'][1], site=True)
    public(f, link_a, True)
    shared = grant(f, 'OPERATE')
    card_action(f, a[2], 'void', {'reason': '操作员不能作废'}, statuses=(403,), user=f.operator)
    shared = grant(f, 'MANAGE', shared)
    mixed_before = f.get('parcels', mixed['parcelId'], site=True)
    card_action(f, a[2], 'void', {'reason': '本实例管理员处理污损'}, user=f.operator)
    card_action(f, b[0], 'void', {'reason': '无权操作其他实例'}, statuses=(403,), user=f.operator)
    f.compare(f.get('parcels', mixed['parcelId'], site=True), mixed_before, 'instance-level void leaves the entire mixed parcel unchanged')
    visible = f.get('parcels', mixed['parcelId'], index=0, user=f.operator)
    f.check(len(visible['groups']) == 1 and visible['groups'][0]['callsignId'] == f.saved['scopes'][0],
            'mixed projection still excludes the other instance group')
    f.check(public(f, link_b)['confirmedAt'] is None, 'other instance confirmation remains untouched')

    f.step = 'wrong recall cancellation, transport exclusion and frozen physical Card'
    sent = dispatch(f, create_parcel(f, command([group(f, 0, Y, [a[4]])])))
    card_action(f, a[4], 'void', {'reason': '运输中未确认不可直接作废'}, statuses=(409,))
    taken = movement(f, sent, a[4])
    shared = grant(f, 'OPERATE', shared)
    cancel = {'requestId': token(), 'version': taken['version'], 'recallId': taken['recalls'][0]['requestId'], 'reason': '误选取回卡片'}
    movement(f, taken, a[4], 'cancel-recall', user=f.operator, statuses=(403,), body=cancel)
    shared = grant(f, 'MANAGE', shared)
    cancelled = movement(f, taken, a[4], 'cancel-recall', user=f.operator, body=cancel)
    f.check(cancelled['recalls'][0]['cancellation']['reason'] == cancel['reason'], 'cancellation retains its reason and original recall')
    card_action(f, a[4], 'void', {'reason': '撤销取回后恢复运输限制'}, statuses=(409,))
    f.compare(f.get('cards', a[4]['cardId']), a[4], 'recall and cancellation never write the Card')

    f.step = 'empty pending parcel ends; offline handover exclusions remain'
    pending = create_parcel(f, command([group(f, 0, X, [eye_a])]))
    emptied = movement(f, pending, eye_a, 'remove-card')
    f.check(emptied['terminated'], 'removing the final Card ends the pending parcel')
    add(f, emptied, [group(f, 0, X, [eye_a])], statuses=(409,))
    offline = f.saved['offlineCard']
    unknown = card_action(f, offline, 'handover', {'status': 'UNKNOWN', 'date': None, 'time': None})
    card_action(f, unknown, 'void', {'reason': '未知面交不能作废'}, statuses=(409,))
    handed = card_action(f, unknown, 'handover', {'status': 'HANDED_OVER', 'date': '2026-10-28', 'time': '13:14'})
    card_action(f, handed, 'void', {'reason': '本轮不放宽已面交'}, statuses=(409,))

    f.step = 'void ends incoming-current relation while retaining the former reply source'
    before = f.get('cardbatches', direct_eye['batchId'])
    voided_eye = card_action(f, direct_eye, 'void', {'reason': '卡面印错，重新办理回卡'})
    links = f.call('GET', f.path('cards', direct_eye['cardId']) + '/received-links', label='read retained incoming-link history')
    f.check(links['items'] and not any(item['current'] for item in links['items']) and voided_eye['eyeball'] == direct_eye['eyeball'],
            'void clears the current incoming relation and preserves its independent historical source')
    unchanged_stock(f, before)
    f.saved['uiReview'] = {'recalledCard': a[0]['cardId'], 'replacement': replacement['cardId'],
                           'mixedParcel': mixed['parcelId'], 'resentParcel': next_parcel['parcelId'],
                           'voidCandidate': a[1]['cardId'], 'cancelledParcel': sent['parcelId']}
    for row in f.saved['publicReceipts']:
        row['confirmed'] = public(f, row)
    f.step = 'freeze all verified business facts and audit history for ordinary-package restart'
    f.freeze()


def main():
    sys.stdout.reconfigure(encoding='utf-8')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--mode', choices=['smoke', 'readback'], required=True)
    parser.add_argument('--run', required=True)
    parser.add_argument('--version', default='3.0.0-m6.3.1')
    args = parser.parse_args()
    f = Fixture(args.mode, args.run)
    try:
        smoke(f, args.version) if args.mode == 'smoke' else f.readback(args.version)
    except Exception as error:
        f.finish(False, error)
        raise SystemExit(1)
    f.finish(True)


if __name__ == '__main__':
    main()
