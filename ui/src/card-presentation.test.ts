import { expect, it } from 'vitest'
import type { Card, CardActions } from './card-api'
import { cardActionAllowed, cardStageText, cardSummary } from './card-presentation'

const saved = (): Card => ({
  cardId: 'card-1',
  callsignId: 'instance-1',
  cardDesignId: 'design-1',
  batchId: 'batch-1',
  designName: '测试卡款',
  version: 9,
  stage: 'MADE',
  released: false,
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
      stationCallsign: 'BI1KBU/P',
      call: 'BA1ABC',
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

it('重新制卡与释放是独立状态，软删除不伪装为释放', () => {
  const card = cardSummary(saved())
  expect(cardStageText({ ...card, stage: 'CREATION' })).toBe('待制卡')
  expect(cardStageText({ ...card, stage: 'REWORK' })).toBe('待重新制卡')
  const deleted = { ...card, stage: 'REWORK' as const, deleted: true }
  expect(cardStageText(deleted)).toBe('待重新制卡')
  expect(cardStageText({ ...card, released: true })).toBe('已释放')
})

const actions = (allowed: CardActions['allowed']): CardActions => ({
  cardId: 'card-1',
  version: 9,
  allowed,
  blocking: null,
  parcelId: null,
  returnPending: false,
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
  const pending = { ...actions(['RESUME_RETURN']), returnPending: true, parcelId: 'parcel-1' }
  expect(cardActionAllowed(pending, 'RESUME_RETURN', 9)).toBe(true)
  for (const action of ['EDIT', 'COMPLETE', 'PACK', 'SOFT_DELETE', 'RELEASE'] as const) {
    expect(cardActionAllowed(pending, action, 9)).toBe(false)
  }
  const deleted = actions(['RETURN_TO_CREATION'])
  expect(cardActionAllowed(deleted, 'RETURN_TO_CREATION', 9)).toBe(true)
  expect(cardActionAllowed(deleted, 'COMPLETE', 9)).toBe(false)
  expect(cardActionAllowed(actions(['RELEASE']), 'RELEASE', 9)).toBe(true)
})
