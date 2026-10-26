import { expect, it } from 'vitest'
import { parcelQsoHints, recipientCallsignSuggestion } from './parcel-form'

it('对完整呼号仅建议已确认的简单后缀归并，保留原始呼号交由卡片显示', () => {
  expect(recipientCallsignSuggestion(' bi1abc ')).toBe('BI1ABC')
  for (const suffix of ['P', 'M', 'MM', 'AM', 'QRP']) {
    expect(recipientCallsignSuggestion(`bi1abc/${suffix.toLowerCase()}`)).toBe('BI1ABC')
  }
})

it('前缀、多段、未知后缀由人工确认，不猜测主呼号', () => {
  for (const value of ['JA1/BI1ABC', 'JA1/BI1ABC/P', 'BI1ABC/7', 'BI1ABC/', '/P']) {
    expect(recipientCallsignSuggestion(value)).toBe('')
  }
})

it('多条QSO仅在每条都有相同完整对方呼号时才给出主呼号建议', () => {
  const base = { address: '', qsoId: 'q1' }
  expect(
    parcelQsoHints([
      { ...base, call: 'BI1ABC/P' },
      { ...base, qsoId: 'q2', call: 'bi1abc/p' },
    ]),
  ).toMatchObject({
    callsignStatus: 'CONSISTENT',
    fullCallsign: 'BI1ABC/P',
    recipientCallsign: 'BI1ABC',
  })
  expect(
    parcelQsoHints([
      { ...base, call: 'BI1ABC' },
      { ...base, qsoId: 'q2', call: '' },
    ]),
  ).toMatchObject({ callsignStatus: 'MISSING', fullCallsign: '', recipientCallsign: '' })
  expect(
    parcelQsoHints([
      { ...base, call: 'BI1ABC' },
      { ...base, qsoId: 'q2', call: 'JA1XYZ' },
    ]),
  ).toMatchObject({ callsignStatus: 'MIXED', fullCallsign: '', recipientCallsign: '' })
})

it('地址候选去除空值和首尾空白后去重，并保留来源QSO', () => {
  expect(
    parcelQsoHints([
      { qsoId: 'q1', call: 'BI1ABC', address: '  1 Main St  ' },
      { qsoId: 'q2', call: 'BI1ABC', address: '1 Main St' },
      { qsoId: 'q3', call: 'BI1ABC', address: '2 Side St' },
      { qsoId: 'q4', call: 'BI1ABC', address: ' ' },
    ]).addressCandidates,
  ).toEqual([
    { address: '1 Main St', qsoIds: ['q1', 'q2'] },
    { address: '2 Side St', qsoIds: ['q3'] },
  ])
})
