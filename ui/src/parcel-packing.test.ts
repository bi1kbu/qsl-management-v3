import { expect, it } from 'vitest'
import {
  packingContact,
  packingErrors,
  packingGroups,
  packingFixedRecipient,
  selectPackingCard,
  parcelCommandUncertain,
  type PackingGroupDraft,
  type PackingCard,
} from './parcel-packing'
const groups: PackingGroupDraft[] = [
  {
    key: 'new',
    callsignId: 'scope-a',
    recipientCallsign: 'BA1ABC',
    email: 'a@example.test',
    cards: [{ cardId: 'a', version: 7, packingRecipientCallsign: 'BA1ABC' } as PackingCard],
  },
  {
    key: 'other',
    callsignId: 'scope-b',
    recipientCallsign: 'BA2ABC',
    email: '',
    cards: [{ cardId: 'b', version: 9, packingRecipientCallsign: 'BA2ABC' } as PackingCard],
  },
  { key: 'empty', callsignId: 'scope-a', recipientCallsign: '', email: '', cards: [] },
]
it('首次选卡一次返回完整新组与首卡，后续选卡保持已选组和其他实例组', () => {
  const first = {
    cardId: 'first',
    version: 1,
    qsoSnapshots: [{ call: 'JA1/BA1ABC/P' }],
    packingRecipientCallsign: 'BA1ABC',
  } as PackingCard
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
it('按服务端确认的收件呼号固定分组，换入不同收件人必须换组', () => {
  const first = { cardId: 'first', version: 1, packingRecipientCallsign: 'BA1ABC' } as PackingCard
  const selected = selectPackingCard([], 'scope-a', '', first)
  expect(packingFixedRecipient(selected.groups[0]!)).toBe('BA1ABC')
  const different = { ...first, cardId: 'different', packingRecipientCallsign: 'BA2ABC' }
  const rejected = selectPackingCard(selected.groups, 'scope-a', selected.targetKey, different)
  expect(rejected.groups).toBe(selected.groups)
  expect(rejected.error).toContain('请换选对应收件组或新建另一组')
  const other = selectPackingCard(selected.groups, 'scope-a', '', different)
  expect(other.groups[1]?.recipientCallsign).toBe('BA2ABC')
})
it('服务端未确认呼号时由人工填写，已有人工值与后续卡片不符时拒绝加入', () => {
  const complex = {
    cardId: 'complex',
    version: 1,
    qsoSnapshots: [{ call: 'BA1ABC/P' }],
    packingRecipientCallsign: null,
  } as PackingCard
  const selected = selectPackingCard([], 'scope-a', '', complex)
  expect(packingFixedRecipient(selected.groups[0]!)).toBe('')
  selected.groups[0]!.recipientCallsign = 'JA1ABC'
  const ordinary = { ...complex, cardId: 'plain', packingRecipientCallsign: 'BA1ABC' }
  expect(
    selectPackingCard(selected.groups, 'scope-a', selected.targetKey, ordinary).error,
  ).toBeTruthy()
  selected.groups[0]!.recipientCallsign = ''
  const fixed = selectPackingCard(selected.groups, 'scope-a', selected.targetKey, ordinary)
  expect(fixed.groups[0]?.recipientCallsign).toBe('BA1ABC')
  expect(packingFixedRecipient(fixed.groups[0]!)).toBe('BA1ABC')
})
it.each([null, undefined])(
  '收件呼号未知 (%s) 的卡片须单独确认后才能加入已有收件组',
  (recipient) => {
    const unknown = {
      cardId: 'unknown',
      version: 4,
      packingRecipientCallsign: recipient,
    } as PackingCard
    const proposed = selectPackingCard(groups, 'scope-a', 'new', unknown)
    expect(proposed.groups).toBe(groups)
    expect(proposed.confirmRecipient).toBe('BA1ABC')
    const updated = groups.map((group) =>
      group.key === 'new' ? { ...group, recipientCallsign: 'JA1XYZ' } : group,
    )
    const stale = selectPackingCard(updated, 'scope-a', 'new', unknown, 'BA1ABC')
    expect(stale.groups).toBe(updated)
    expect(stale.confirmRecipient).toBe('JA1XYZ')
    const confirmed = selectPackingCard(groups, 'scope-a', 'new', unknown, 'BA1ABC')
    expect(confirmed.groups[0]?.cards).toEqual([...groups[0]!.cards, unknown])
    expect(confirmed.groups).toHaveLength(groups.length)
    const manual = selectPackingCard(groups, 'scope-a', 'empty', unknown)
    expect(manual.confirmRecipient).toBeUndefined()
    expect(manual.groups[2]).toMatchObject({ recipientCallsign: '', cards: [unknown] })
  },
)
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
    addressLine1: '北京市海淀区',
    addressLine2: '示例路  1 号',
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
    addressLine1: '北京市海淀区',
    addressLine2: '示例路  1 号',
    postalCode: null,
    country: 'CN',
    phone: null,
  })
  expect(packingErrors(groups, packingContact('BUREAU', contact, null, null))).toContain(
    '请选用正式卡片局，并核对本次中转快照。',
  )
  expect(packingErrors(groups, packingContact('BUREAU', contact, 'bureau', 3))).toEqual([])
  const bureau = packingContact('BUREAU', contact, 'bureau', 3)
  expect(bureau).toMatchObject({
    addressLine1: contact.addressLine1,
    addressLine2: contact.addressLine2,
  })
  expect(packingErrors(groups, { ...bureau, addressLine1: null })).toEqual([])
  expect(packingErrors(groups, { ...bureau, addressLine2: ' ' })).toContain(
    '请填写物理包裹收件人和街道、门牌号等详细地址。',
  )
  expect(packingErrors([])).toContain('请至少选择一张卡片。')
})
it('复核包裹时提示整理多行卡面原文，地址长度合计以两行内容为准', () => {
  const contact = packingContact(
    'DIRECT',
    {
      recipient: '收件人',
      addressLine1: '市区',
      addressLine2: 'A'.repeat(1998),
      country: '中国',
      postalCode: '123456',
      email: null,
      phone: null,
    },
    null,
    null,
  )
  expect(packingErrors(groups, contact)).toEqual([])
  expect(
    packingErrors(groups, { ...contact, addressLine2: contact.addressLine2 + 'B' })[0],
  ).toContain('2000')
  expect(packingErrors(groups, { ...contact, addressLine2: '街道\n门牌号' })[0]).toContain('换行')
})
it('未知响应一旦发生，之后403或409仍冻结原请求；首次明确校验错误可更正', () => {
  expect(parcelCommandUncertain(false, undefined)).toBe(true)
  expect(parcelCommandUncertain(false, 503)).toBe(true)
  expect(parcelCommandUncertain(true, 403)).toBe(true)
  expect(parcelCommandUncertain(true, 409)).toBe(true)
  expect(parcelCommandUncertain(false, 409)).toBe(false)
})
