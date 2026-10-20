import { expect, it } from 'vitest'
import type { ParcelSummary } from './parcel-api'
import { parcelCanOperate, parcelReceiptText, parcelStageText } from './parcel-presentation'

const parcel = (): ParcelSummary => ({
  parcelId: 'parcel-1',
  version: 5,
  route: 'DIRECT',
  groups: [],
  dispatch: null,
  terminated: false,
  returnTask: null,
  auditPending: false,
  createdBy: 'owner',
  createdAt: '2026-10-20T00:00:00Z',
  updatedBy: 'owner',
  updatedAt: '2026-10-20T00:00:00Z',
})

it('退空包保留已退空状态，空确认组不显示为已收件且不能再次办理', () => {
  const empty = { ...parcel(), terminated: true }
  expect(parcelStageText(empty)).toBe('已退空')
  expect(parcelReceiptText(empty)).toBe('不适用')
  expect(parcelCanOperate(empty)).toBe(false)
  expect(parcelReceiptText(parcel())).toBe('未确认收到')
})

it('退回中即使已清空卡片也显示未完成，锁定正常包裹动作直到任务完成', () => {
  const pending = {
    ...parcel(),
    terminated: true,
    returnTask: {
      requestId: 'request-1',
      cardId: 'card-1',
      actor: 'owner',
      at: '2026-10-20T00:00:00Z',
      completed: false,
    },
  }
  expect(parcelStageText(pending)).toBe('退回未完成')
  expect(parcelCanOperate(pending)).toBe(false)
  expect(parcelReceiptText(pending)).toBe('不适用')
  expect(
    parcelStageText({ ...pending, returnTask: { ...pending.returnTask, completed: true } }),
  ).toBe('已退空')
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
