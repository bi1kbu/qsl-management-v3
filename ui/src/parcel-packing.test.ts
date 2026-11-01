import { expect, it } from 'vitest'
import type { Card } from './card-api'
import {
  packingContact,
  packingErrors,
  packingGroups,
  packingFixedRecipient,
  selectPackingCard,
  parcelCommandUncertain,
  type PackingGroupDraft,
} from './parcel-packing'
const groups: PackingGroupDraft[] = [
  {
    key: 'new',
    callsignId: 'scope-a',
    recipientCallsign: 'BA1ABC',
    email: 'a@example.test',
    cards: [{ cardId: 'a', version: 7 } as Card],
  },
  {
    key: 'other',
    callsignId: 'scope-b',
    recipientCallsign: 'BA2ABC',
    email: '',
    cards: [{ cardId: 'b', version: 9 } as Card],
  },
  { key: 'empty', callsignId: 'scope-a', recipientCallsign: '', email: '', cards: [] },
]
it('首次选卡一次返回完整新组与首卡，后续选卡保持已选组和其他实例组', () => {
  const first = { cardId: 'first', version: 1, qsoSnapshots: [{ call: 'BA1ABC/P' }] } as Card
  const second = { ...first, cardId: 'second' }
  const selected = selectPackingCard([], 'scope-a', '', first)
  expect(selected.groups).toHaveLength(1)
  expect(selected.groups[0]?.recipientCallsign).toBe('BA1ABC')
  expect(selected.groups[0]?.cards).toEqual([first])
  const appended = selectPackingCard(selected.groups, 'scope-a', selected.targetKey, second)
  expect(appended.targetKey).toBe(selected.targetKey)
  expect(appended.groups[0]?.cards).toEqual([first, second])
  const otherScope = selectPackingCard(appended.groups, 'scope-b', selected.targetKey, first)
  expect(otherScope.groups).toHaveLength(2)
  expect(otherScope.groups[0]).toEqual(appended.groups[0])
  expect(otherScope.groups[1]?.callsignId).toBe('scope-b')
})
it('普通或单已知后缀主体固定，换入不同主体必须换组并保留原选择', () => {
  const first = { cardId: 'first', version: 1, qsoSnapshots: [{ call: 'BA1ABC/P' }] } as Card
  const selected = selectPackingCard([], 'scope-a', '', first)
  expect(packingFixedRecipient(selected.groups[0]!)).toBe('BA1ABC')
  const different = { ...first, cardId: 'different', qsoSnapshots: [{ call: 'BA2ABC' }] } as Card
  const rejected = selectPackingCard(selected.groups, 'scope-a', selected.targetKey, different)
  expect(rejected.groups).toBe(selected.groups)
  expect(rejected.error).toContain('请换选对应主呼号组或新建另一组')
  const other = selectPackingCard(selected.groups, 'scope-a', '', different)
  expect(other.groups[1]?.recipientCallsign).toBe('BA2ABC')
})
it('复杂呼号保留人工主号；空组收到可确定主体时固定，不能暗改已有人工主号', () => {
  const complex = {
    cardId: 'complex',
    version: 1,
    qsoSnapshots: [{ call: 'JA1/BA1ABC/P' }],
  } as Card
  const selected = selectPackingCard([], 'scope-a', '', complex)
  expect(packingFixedRecipient(selected.groups[0]!)).toBe('')
  selected.groups[0]!.recipientCallsign = 'JA1ABC'
  const ordinary = { ...complex, cardId: 'plain', qsoSnapshots: [{ call: 'BA1ABC' }] } as Card
  expect(
    selectPackingCard(selected.groups, 'scope-a', selected.targetKey, ordinary).error,
  ).toBeTruthy()
  selected.groups[0]!.recipientCallsign = ''
  const fixed = selectPackingCard(selected.groups, 'scope-a', selected.targetKey, ordinary)
  expect(fixed.groups[0]?.recipientCallsign).toBe('BA1ABC')
  expect(packingFixedRecipient(fixed.groups[0]!)).toBe('BA1ABC')
})
it('多实例多卡提交保留每张版本与每组邮箱，空草稿不形成确认组', () => {
  expect(packingGroups(groups)).toEqual([
    {
      callsignId: 'scope-a',
      recipientCallsign: 'BA1ABC',
      email: 'a@example.test',
      cards: [{ cardId: 'a', cardVersion: 7 }],
    },
    {
      callsignId: 'scope-b',
      recipientCallsign: 'BA2ABC',
      email: null,
      cards: [{ cardId: 'b', cardVersion: 9 }],
    },
  ])
})
it('物理快照与组邮箱分开，直邮不能夹带卡片局来源', () => {
  const contact = {
    recipient: '姓名',
    address: '地址',
    postalCode: '',
    country: 'CN',
    phone: null,
    email: 'never-physical@example.test',
  }
  expect(packingContact('DIRECT', contact, 'old-bureau', 3)).toEqual({
    route: 'DIRECT',
    bureauId: null,
    bureauVersion: null,
    recipient: '姓名',
    address: '地址',
    postalCode: null,
    country: 'CN',
    phone: null,
  })
  expect(packingErrors(groups, packingContact('BUREAU', contact, null, null))).toContain(
    '请选用正式卡片局，并核对本次中转快照。',
  )
  expect(packingErrors(groups, packingContact('BUREAU', contact, 'bureau', 3))).toEqual([])
  expect(packingErrors([])).toContain('请至少选择一张卡片。')
})
it('未知响应一旦发生，之后403或409仍冻结原请求；首次明确校验错误可更正', () => {
  expect(parcelCommandUncertain(false, undefined)).toBe(true)
  expect(parcelCommandUncertain(false, 503)).toBe(true)
  expect(parcelCommandUncertain(true, 403)).toBe(true)
  expect(parcelCommandUncertain(true, 409)).toBe(true)
  expect(parcelCommandUncertain(false, 409)).toBe(false)
})
