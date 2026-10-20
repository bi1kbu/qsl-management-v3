import { expect, it } from 'vitest'
import { recipientCallsignSuggestion } from './parcel-form'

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
