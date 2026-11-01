import { expect, it } from 'vitest'
import type { Card, CardActions } from './card-api'
import {
  cardActionVisible,
  cardActionAllowed,
  cardStageText,
  cardDeliveryText,
  cardSummary,
  cardTypeText,
} from './card-presentation'

const saved = (): Card => ({
  cardId: 'card-1',
  callsignId: 'instance-1',
  cardDesignId: 'design-1',
  batchId: 'batch-1',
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

it('列表寄送事实使用与筛选一致的中文状态', () => {
  expect(
    ['UNPACKED', 'AWAITING_DISPATCH', 'DISPATCHED', 'RECEIVED', 'OPERATION_PENDING'].map((value) =>
      cardDeliveryText(value as Parameters<typeof cardDeliveryText>[0]),
    ),
  ).toEqual(['未打包', '待投递', '已投递未确认', '已确认收到', '包裹操作待补审计'])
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
