import { expect, it } from 'vitest'
import { handoverStatusText, handoverTimeErrors } from './handover-form'
it('已面交须有真实UTC日期时间，分钟和秒精度均保留且不虚构未知日期', () => {
  expect(handoverTimeErrors('HANDED_OVER', '2026-10-26', '23:59')).toEqual([])
  expect(handoverTimeErrors('HANDED_OVER', '2028-02-29', '00:00:01')).toEqual([])
  for (const [date, time] of [
    ['', ''],
    ['2026-02-29', '12:00'],
    ['2026-10-26', '24:00'],
    ['0000-01-01', '00:00'],
  ]) {
    expect(handoverTimeErrors('HANDED_OVER', date, time)).toHaveLength(1)
  }
})
it('未知或核实未面交不要求实际时间，展示保留三种独立事实', () => {
  expect(handoverTimeErrors('UNKNOWN', '', '')).toEqual([])
  expect(handoverTimeErrors('NOT_HANDED_OVER', '', '')).toEqual([])
  expect(handoverStatusText('UNKNOWN')).toBe('面交状态未知')
  expect(handoverStatusText('HANDED_OVER')).toBe('已面交')
  expect(handoverStatusText('NOT_HANDED_OVER')).toBe('未面交')
})
