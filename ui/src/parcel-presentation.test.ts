import { expect, it } from 'vitest'
import type { ParcelSummary } from './parcel-api'
import {
  parcelCanOperate,
  parcelCardReceiptText,
  parcelReceiptText,
  parcelStageText,
} from './parcel-presentation'

const parcel = (): ParcelSummary => ({
  parcelId: 'parcel-1',
  version: 5,
  route: 'DIRECT',
  bureauId: null,
  bureauName: null,
  bureauVersion: null,
  partial: false,
  canManage: true,
  canRetryAudit: true,
  canCancelRecall: true,
  recalls: [],
  removals: [],
  resendOrigins: [],
  groups: [],
  dispatch: null,
  terminated: false,
  auditPending: false,
  createdBy: 'owner',
  createdAt: '2026-10-20T00:00:00Z',
  updatedBy: 'owner',
  updatedAt: '2026-10-20T00:00:00Z',
})

const group = (
  groupId: string,
  cardId: string,
  received = false,
): ParcelSummary['groups'][number] => ({
  groupId,
  callsignId: 'instance-' + groupId,
  senderCallsign: 'BI1M601',
  recipientCallsign: 'BG4M601',
  email: null,
  active: !!cardId,
  cardIds: cardId ? [cardId] : [],
  receipt: received ? { method: 'LINK', at: '2026-10-28T00:00:00Z' } : null,
})

it('卡片只显示自己所在组的收件事实，不由同包其他组覆盖', () => {
  const mixed = { ...parcel(), groups: [group('a', 'card-a', true), group('b', 'card-b')] }
  expect(parcelCardReceiptText(mixed, 'card-a')).toBe('已确认收到')
  expect(parcelCardReceiptText(mixed, 'card-b')).toBe('未确认收到')
  expect(
    parcelCardReceiptText(
      { ...mixed, groups: [...mixed.groups, group('old', '', true)] },
      'card-b',
    ),
  ).toBe('未确认收到')
})

it('找不到或重复命中卡片确认组时明确待核对，不能借用其他组确认结果', () => {
  const mixed = { ...parcel(), groups: [group('a', 'card-a', true)] }
  expect(parcelCardReceiptText(mixed, 'missing-card')).toBe('收件结果待核对')
  expect(
    parcelCardReceiptText(
      { ...mixed, groups: [...mixed.groups, group('duplicate', 'card-a')] },
      'card-a',
    ),
  ).toBe('收件结果待核对')
  expect(parcelCardReceiptText({ ...mixed, terminated: true }, 'card-a')).toBe('不适用')
})

it('已退空的历史确认组不影响仍有卡片组的整体收件结果', () => {
  expect(
    parcelReceiptText({
      ...parcel(),
      groups: [group('active', 'card-a', true), group('empty', '')],
    }),
  ).toBe('已确认收到')
  expect(
    parcelReceiptText({
      ...parcel(),
      groups: [group('active', 'card-a'), group('empty', '', true)],
    }),
  ).toBe('未确认收到')
  expect(parcelReceiptText({ ...parcel(), groups: [group('empty', '', true)] })).toBe('未确认收到')
})

it('多个非空组按已有确认事实分别显示未确认、部分确认和全部确认', () => {
  expect(
    parcelReceiptText({ ...parcel(), groups: [group('a', 'card-a'), group('b', 'card-b')] }),
  ).toBe('未确认收到')
  expect(
    parcelReceiptText({
      ...parcel(),
      groups: [group('a', 'card-a', true), group('b', 'card-b'), group('empty', '', true)],
    }),
  ).toBe('部分确认收到')
  expect(
    parcelReceiptText({
      ...parcel(),
      groups: [group('a', 'card-a', true), group('b', 'card-b', true), group('empty', '')],
    }),
  ).toBe('已确认收到')
})

it('退空包保留已退空状态，空确认组不显示为已收件且不能再次办理', () => {
  const empty = { ...parcel(), terminated: true }
  expect(parcelStageText(empty)).toBe('已退空')
  expect(parcelReceiptText(empty)).toBe('不适用')
  expect(parcelCanOperate(empty)).toBe(false)
  expect(parcelReceiptText(parcel())).toBe('未确认收到')
})

it('移出退空后仍保留审计待补标记，补齐也不会重新启用空包', () => {
  const pending = { ...parcel(), terminated: true, auditPending: true }
  expect(parcelStageText(pending)).toBe('已退空')
  expect(parcelCanOperate(pending)).toBe(false)
  expect(parcelReceiptText(pending)).toBe('不适用')
  expect(parcelCanOperate({ ...pending, auditPending: false })).toBe(false)
})

it('正常包裹仍分别表达投递与对方确认，审计失败不放行操作', () => {
  const normal = parcel()
  expect(parcelStageText(normal)).toBe('待投递')
  expect(parcelCanOperate(normal)).toBe(true)
  expect(parcelCanOperate({ ...normal, auditPending: true })).toBe(false)
  const dispatched = {
    ...normal,
    dispatch: { method: '邮寄', trackingNumber: null, actor: 'owner', at: normal.createdAt },
    groups: [
      {
        groupId: 'group-1',
        callsignId: 'instance-1',
        senderCallsign: 'BI1KBU',
        recipientCallsign: 'BA1ABC',
        email: null,
        active: true,
        cardIds: ['card-1'],
        receipt: null,
      },
    ],
  }
  expect(parcelStageText(dispatched)).toBe('已投递')
  expect(parcelReceiptText(dispatched)).toBe('未确认收到')
  expect(
    parcelReceiptText({
      ...dispatched,
      groups: [
        { ...dispatched.groups[0]!, receipt: { method: 'PUBLIC_LINK', at: normal.createdAt } },
      ],
    }),
  ).toBe('已确认收到')
})

it('混包不暴露对端动作明细，仍用整包审计状态阻止办理', () => {
  const pending = { ...parcel(), auditPending: true, removals: [] }
  expect(parcelCanOperate(pending)).toBe(false)
  expect(parcelStageText(pending)).toBe('待投递')
})
