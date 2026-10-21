import { describe, expect, it } from 'vitest'
import { verifiedAtUtc } from './reference-form'

describe('地址核实时间UTC输入', () => {
  it('分钟输入补齐Instant所需的秒，不按浏览器本地时区换算', () => {
    expect(verifiedAtUtc('2026-10-20T12:30')).toBe('2026-10-20T12:30:00Z')
    expect(verifiedAtUtc('2026-10-20T12:30Z')).toBe('2026-10-20T12:30:00Z')
  })
  it('保留已有秒、零值和最高纳秒精度', () => {
    expect(verifiedAtUtc('2026-10-20T12:30:07')).toBe('2026-10-20T12:30:07Z')
    expect(verifiedAtUtc('2026-10-20T00:00:00.123456789Z')).toBe('2026-10-20T00:00:00.123456789Z')
    expect(verifiedAtUtc('2026-10-20T12:30:07.120')).toBe('2026-10-20T12:30:07.120Z')
  })
  it('未知留空，不虚构核实时间', () => {
    expect(verifiedAtUtc('')).toBeNull()
    expect(verifiedAtUtc('  ')).toBeNull()
  })
  it('拒绝不存在的日期、非法时刻、本地偏移和超出Instant精度的输入', () => {
    expect(verifiedAtUtc('2024-02-29T23:59')).toBe('2024-02-29T23:59:00Z')
    for (const value of [
      '2026-02-29T12:00',
      '2026-04-31T12:00',
      '2026-10-20T24:00',
      '2026-10-20T12:60',
      '2026-10-20T12:30+08:00',
      '2026-10-20T12:30:00.1234567890',
    ]) {
      expect(() => verifiedAtUtc(value)).toThrow()
    }
  })
})
