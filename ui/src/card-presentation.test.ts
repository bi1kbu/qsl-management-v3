import { expect, it } from 'vitest'
import type { Card, CardActions } from './card-api'
import {
  cardActionVisible,
  cardActionAllowed,
  cardContactTime,
  cardQsoDateRange,
  cardStageText,
  cardDeliveryText,
  cardSummary,
  cardTypeText,
  productionMethodText,
  postalDeliveryText,
} from './card-presentation'

const saved = (): Card => ({
  cardId: 'card-1',
  callsignId: 'instance-1',
  cardDesignId: 'design-1',
  designName: '测试卡款',
  version: 9,
  stage: 'MADE',
  released: false,
  voiding: null,
  deleted: false,
  auditPending: false,
  createdBy: 'owner',
  createdAt: '2026-10-18T23:59:00Z',
  updatedBy: 'maker',
  updatedAt: '2026-10-19T00:01:00Z',
  production: { method: 'EXTERNAL_PRINT', actor: 'maker', at: '2026-10-19T00:01:00Z' },
  image: null,
  currentQsoIds: ['qso-1'],
  qsoSnapshots: [
    {
      qsoId: 'qso-1',
      activityId: 'activity-1',
      activityName: null,
      stationCallsign: 'BI1KBU/P',
      call: 'BA1ABC',
      callSubject: null,
      myRig: null,
      myAntenna: null,
      myFeedline: null,
      txPwr: null,
      rig: null,
      antenna: null,
      feedline: null,
      rxPwr: null,
      qsoDate: '2026-10-18',
      timeOn: '23:58',
      mode: 'CW',
      band: '20m',
      freq: null,
      myCity: '北京',
      myGridsquare: null,
      qth: null,
      address: '上海市邮寄地址',
      gridsquare: null,
    },
  ],
  release: null,
  deletion: null,
})

it('通联与交换显示所选时区并保留原精度，缺少日期或时刻时显示已知 UTC 资料', () => {
  expect(cardContactTime('2026-10-18', '23:58', 'Asia/Shanghai')).toBe('2026-10-19 07:58 UTC+08:00')
  expect(cardContactTime('2026-10-18', '23:58:21', 'UTC')).toBe('2026-10-18 23:58:21 UTC')
  expect(cardContactTime('2026-10-18', null, 'Asia/Shanghai')).toBe('2026-10-18 UTC · 时间未记录')
  expect(cardContactTime(null, '23:58', 'Asia/Shanghai')).toBe('23:58 UTC · 日期未记录')
  expect(cardContactTime(null, null, 'UTC')).toBe('日期和时间未记录')
})

it('合卡日期只展示已记录的 UTC 自然日，提示部分或全部缺项', () => {
  const range = { firstDate: '2026-10-18', lastDate: '2026-10-20', datedCount: 2 }
  expect(cardQsoDateRange(range, 3)).toBe('2026-10-18 至 2026-10-20 UTC · 1 条未记录日期')
  expect(cardQsoDateRange({ ...range, lastDate: range.firstDate }, 2)).toBe('2026-10-18 UTC')
  expect(cardQsoDateRange({ firstDate: null, lastDate: null, datedCount: 0 }, 2)).toBe(
    '通联日期均未记录',
  )
})

it('列表寄送事实使用与筛选一致的中文状态', () => {
  expect(
    ['UNPACKED', 'AWAITING_DISPATCH', 'DISPATCHED', 'RECEIVED', 'OPERATION_PENDING'].map((value) =>
      cardDeliveryText(value as Parameters<typeof cardDeliveryText>[0]),
    ),
  ).toEqual(['未打包', '待投递', '已投递未确认', '已确认收到', '寄送操作待补审计'])
})

it('完整快照读取后摘要采用同一版本和制卡事实，不保留旧的待制卡状态', () => {
  const card = saved()
  const summary = cardSummary(card)
  expect(summary.version).toBe(9)
  expect(summary.stage).toBe('MADE')
  expect(summary.production).toEqual(card.production)
  expect(summary.updatedBy).toBe('maker')
  expect(summary.updatedAt).toBe('2026-10-19T00:01:00Z')
  expect(summary.qsoCount).toBe(1)
  expect(summary).not.toHaveProperty('qsoSnapshots')
  expect(summary).not.toHaveProperty('image')
  expect(cardStageText(summary)).toBe('已制卡')
})

it('已制卡但制作资料未记录时保持未知，不推成外部打印', () => {
  const card = { ...saved(), production: { method: null, actor: null, at: null } }
  const summary = cardSummary(card)
  expect(cardStageText(summary)).toBe('已制卡')
  expect(summary.production).toEqual({ method: null, actor: null, at: null })
  expect(productionMethodText(null)).toBe('未记录')
  expect(productionMethodText('HANDWRITTEN')).toBe('手写')
  expect(productionMethodText('EXTERNAL_PRINT')).toBe('外部打印')
})

it('作废保留耗用，软删除和释放分别表达', () => {
  const card = cardSummary(saved())
  expect(cardStageText({ ...card, stage: 'CREATION' })).toBe('待制卡')
  const deleted = { ...card, deleted: true }
  expect(cardStageText(deleted)).toBe('已制卡')
  expect(cardStageText({ ...card, released: true })).toBe('已释放')
  const voiding = { version: 9, reason: '印错', actor: 'manager', at: card.updatedAt }
  expect(cardStageText({ ...card, voiding })).toBe('已作废（保留耗用）')
  expect(cardSummary({ ...saved(), voiding }).voiding).toEqual(voiding)
})

const actions = (allowed: CardActions['allowed']): CardActions => ({
  cardId: 'card-1',
  version: 9,
  allowed,
  blocking: null,
  parcelId: null,
  operationPending: false,
})

it('动作未读取、读取失败或版本过时时不依据卡片制作阶段推断权限', () => {
  expect(cardActionAllowed(undefined, 'EDIT', 9)).toBe(false)
  expect(cardActionAllowed(actions(['EDIT']), 'EDIT', undefined)).toBe(false)
  expect(cardActionAllowed(actions(['EDIT']), 'EDIT', 10)).toBe(false)
  expect(cardActionAllowed(actions([]), 'EDIT', 9)).toBe(false)
  expect(cardActionAllowed(actions(['EDIT', 'COMPLETE']), 'EDIT', 9)).toBe(true)
  expect(cardActionAllowed(actions(['EDIT', 'COMPLETE']), 'RELEASE', 9)).toBe(false)
})

it('被锁定退回任务只呈现服务端授予的继续动作，软删后仍可逐级退回释放', () => {
  const pending = { ...actions(['RECALL_CARD']), operationPending: true, parcelId: 'parcel-1' }
  expect(cardActionAllowed(pending, 'RECALL_CARD', 9)).toBe(true)
  for (const action of ['EDIT', 'COMPLETE', 'PACK', 'SOFT_DELETE', 'RELEASE'] as const) {
    expect(cardActionAllowed(pending, action, 9)).toBe(false)
  }
  const deleted = actions(['VOID'])
  expect(cardActionAllowed(deleted, 'VOID', 9)).toBe(true)
  expect(cardActionAllowed(deleted, 'COMPLETE', 9)).toBe(false)
  expect(cardActionAllowed(actions(['RELEASE']), 'RELEASE', 9)).toBe(true)
})

it('只读隐藏写入动作，操作可释放而管理才可软删除，服务端拒绝与版本变化始终优先', () => {
  const allowed = actions(['EDIT', 'PACK', 'RELEASE', 'SOFT_DELETE', 'VOID'])
  const read = { canContinueCards: false, canManageExistingCards: false }
  const operate = { canContinueCards: true, canManageExistingCards: false }
  const manage = { canContinueCards: true, canManageExistingCards: true }
  for (const action of allowed.allowed)
    expect(cardActionVisible(read, allowed, action, 9)).toBe(false)
  expect(cardActionVisible(operate, allowed, 'RELEASE', 9)).toBe(true)
  expect(cardActionVisible(operate, allowed, 'SOFT_DELETE', 9)).toBe(false)
  expect(cardActionVisible(operate, allowed, 'VOID', 9)).toBe(false)
  expect(cardActionVisible(manage, allowed, 'VOID', 9)).toBe(true)
  expect(cardActionVisible(manage, allowed, 'SOFT_DELETE', 9)).toBe(true)
  expect(cardActionVisible(manage, actions([]), 'SOFT_DELETE', 9)).toBe(false)
  expect(cardActionVisible(manage, allowed, 'SOFT_DELETE', 10)).toBe(false)
})

it('线下眼球与逐卡面交状态分别表达，不冒充包裹寄送', () => {
  expect(cardTypeText('EYEBALL_OFFLINE')).toBe('线下眼球卡')
  expect(cardDeliveryText('OFFLINE_PENDING')).toBe('待面交')
  expect(cardDeliveryText('OFFLINE_UNKNOWN')).toBe('面交状态未知')
  expect(cardDeliveryText('HANDED_OVER')).toBe('已面交')
  const card = saved()
  card.handover = {
    status: 'UNKNOWN',
    date: null,
    time: null,
    actor: 'maker',
    at: '2026-10-26T00:00:00Z',
  }
  expect(cardSummary(card).handover).toEqual(card.handover)
})

it('无包裹原次寄送保留未知时间，摘要与详情展示相同原事实', () => {
  const card = saved()
  card.postalDelivery = { dispatchedAt: null, receipt: null, recalls: [] }
  expect(postalDeliveryText(card.postalDelivery)).toBe('原次寄送已寄出，尚未确认收到')
  expect(cardSummary(card).postalDelivery).toEqual(card.postalDelivery)
  card.postalDelivery.receipt = { actor: null, at: null }
  expect(postalDeliveryText(card.postalDelivery)).toBe('原次寄送已确认收到')
  card.postalDelivery.recalls.push({
    requestId: 'recall',
    actor: 'owner',
    at: card.createdAt,
    note: null,
    cancellation: null,
  })
  expect(postalDeliveryText(card.postalDelivery)).toBe('已取回待重寄')
  card.postalDelivery.recalls[0]!.cancellation = {
    actor: 'owner',
    at: card.createdAt,
    reason: '误登记',
  }
  expect(postalDeliveryText(card.postalDelivery)).toBe('原次寄送已确认收到')
})

it('原次人工确认和撤销须管理权限，实际取回沿用操作权限，版本变化不放行', () => {
  const allowed = actions([
    'CONFIRM_POSTAL_RECEIPT',
    'RECALL_POSTAL_DELIVERY',
    'CANCEL_POSTAL_RECALL',
  ])
  const operate = { canContinueCards: true, canManageExistingCards: false }
  const manage = { canContinueCards: true, canManageExistingCards: true }
  expect(cardActionVisible(operate, allowed, 'RECALL_POSTAL_DELIVERY', 9)).toBe(true)
  expect(cardActionVisible(operate, allowed, 'CONFIRM_POSTAL_RECEIPT', 9)).toBe(false)
  expect(cardActionVisible(operate, allowed, 'CANCEL_POSTAL_RECALL', 9)).toBe(false)
  for (const action of allowed.allowed) {
    expect(cardActionVisible(manage, allowed, action, 9)).toBe(true)
    expect(cardActionVisible(manage, allowed, action, 10)).toBe(false)
    expect(cardActionVisible(manage, actions([]), action, 9)).toBe(false)
  }
})
