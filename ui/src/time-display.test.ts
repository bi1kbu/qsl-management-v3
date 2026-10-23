import { describe, expect, it } from 'vitest'
import { displayInstant, displayQsoEndTime, displayQsoTime, displayTimeText } from './time-display'

describe('时间显示换算', () => {
  it('默认 UTC 展示保留分钟精度，不补出未知秒数', () => {
    expect(displayQsoTime('2026-10-18', '23:34', 'UTC')).toEqual({
      date: '2026-10-18',
      time: '23:34',
      offset: 'UTC',
    })
  })

  it('正负时区跨日时保留日期和原有分钟/秒精度', () => {
    expect(displayQsoTime('2026-12-31', '23:34', 'Asia/Shanghai')).toEqual({
      date: '2027-01-01',
      time: '07:34',
      offset: 'UTC+08:00',
    })
    expect(displayQsoTime('2026-01-01', '01:02:03', 'America/New_York')).toEqual({
      date: '2025-12-31',
      time: '20:02:03',
      offset: 'UTC-05:00',
    })
    expect(displayQsoTime('2026-10-18', '00:00', 'UTC')?.time).toBe('00:00')
  })

  it('使用记录发生时的实际偏移，而非浏览器当前日期偏移', () => {
    expect(displayQsoTime('2026-01-15', '12:00', 'America/New_York')?.offset).toBe('UTC-05:00')
    expect(displayQsoTime('2026-07-15', '12:00', 'America/New_York')?.offset).toBe('UTC-04:00')
    expect(displayQsoTime('2026-10-18', '00:00', 'Asia/Kathmandu')).toEqual({
      date: '2026-10-18',
      time: '05:45',
      offset: 'UTC+05:45',
    })
  })

  it('夏令时跳过不存在的本地时间，重复时刻用实际偏移区分', () => {
    expect(displayQsoTime('2026-03-08', '06:59:59', 'America/New_York')?.time).toBe('01:59:59')
    expect(displayQsoTime('2026-03-08', '07:00:00', 'America/New_York')?.time).toBe('03:00:00')
    expect(displayQsoTime('2026-11-01', '05:30', 'America/New_York')).toEqual({
      date: '2026-11-01',
      time: '01:30',
      offset: 'UTC-04:00',
    })
    expect(displayQsoTime('2026-11-01', '06:30', 'America/New_York')).toEqual({
      date: '2026-11-01',
      time: '01:30',
      offset: 'UTC-05:00',
    })
  })

  it.each([
    ['', ''],
    ['2026-10-18', ''],
    ['', '12:34'],
    ['2026-02-29', '12:34'],
    ['2026-04-31', '12:34'],
    ['2026-13-01', '12:34'],
    ['2026-10-18', '24:00'],
    ['2026-10-18', '12:60'],
    ['2026-10-18', '12:34:60'],
    ['2026-10-18', '12:3'],
  ])('不猜测或自动归一不完整/非法 UTC 日期时间：%s %s', (date, time) => {
    expect(displayQsoTime(date, time, 'Asia/Shanghai')).toBeUndefined()
  })

  it.each([
    [null, null],
    [null, '12:34'],
    ['2026-10-18', null],
  ] as const)('缺少历史日期或时间时不尝试换算：%s %s', (date, time) => {
    expect(displayQsoTime(date, time, 'Asia/Shanghai')).toBeUndefined()
  })

  it('接受真实闰日，Instant 也须明确带 UTC 标记且日期有效', () => {
    expect(displayQsoTime('2024-02-29', '12:34', 'UTC')?.date).toBe('2024-02-29')
    expect(displayInstant('2026-10-18T23:59:01.123456Z', 'Asia/Shanghai')).toEqual({
      date: '2026-10-19',
      time: '07:59:01',
      offset: 'UTC+08:00',
    })
    expect(displayInstant('2026-10-18T12:34:56', 'UTC')).toBeUndefined()
    expect(displayInstant('2026-02-30T12:34:56Z', 'UTC')).toBeUndefined()
    expect(displayTimeText(undefined)).toBe('时间资料不完整或无效，无法换算')
  })

  it('按显式结束日期换算；缺少日期时依不足24小时语义推算且只标记显示值', () => {
    expect(
      displayQsoEndTime('2026-10-18', '23:00', '2026-10-19', '01:00', 'Asia/Shanghai'),
    ).toEqual({
      value: { date: '2026-10-19', time: '09:00', offset: 'UTC+08:00' },
      dateInferred: false,
    })
    expect(displayQsoEndTime('2026-10-18', '23:55', undefined, '01:00', 'UTC')).toEqual({
      value: { date: '2026-10-19', time: '01:00', offset: 'UTC' },
      dateInferred: true,
    })
    expect(displayQsoEndTime('2026-10-18', '12:00', undefined, '12:30', 'UTC')?.value.date).toBe(
      '2026-10-18',
    )
  })

  it('分钟精度时不猜测秒数，缺少必要结束时间或开始信息时不换算', () => {
    expect(displayQsoEndTime('2026-10-18', '23:59:59', undefined, '00:00', 'UTC')?.value.date).toBe(
      '2026-10-19',
    )
    expect(displayQsoEndTime('2026-10-18', '12:00', undefined, '12:00:01', 'UTC')?.value.date).toBe(
      '2026-10-18',
    )
    expect(displayQsoEndTime('2026-10-18', '12:00', '2026-10-19', undefined, 'UTC')).toBeUndefined()
    expect(displayQsoEndTime(undefined, undefined, undefined, '12:00', 'UTC')).toBeUndefined()
    expect(displayQsoEndTime('9999-12-31', '23:59', undefined, '00:00', 'UTC')).toBeUndefined()
  })
})
