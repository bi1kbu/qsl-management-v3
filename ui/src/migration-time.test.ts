import { afterEach, describe, expect, it, vi } from 'vitest'
import { captureMigrationTimeContext } from './migration-time'
import { useTimeDisplay } from './use-time-display'

afterEach(() => vi.restoreAllMocks())

describe('迁移源浏览器时区', () => {
  it('页头选择UTC显示时仍读取浏览器时区，并固定原计划供续办使用', () => {
    const original = Intl.DateTimeFormat().resolvedOptions()
    const zone = vi.spyOn(Intl.DateTimeFormat.prototype, 'resolvedOptions')
    zone.mockReturnValue({ ...original, timeZone: 'America/New_York' })
    useTimeDisplay().setMode('utc')
    const firstPlan = captureMigrationTimeContext()
    expect(firstPlan).toEqual({ browserTimeZone: 'America/New_York' })
    expect(useTimeDisplay().timeZone.value).toBe('UTC')

    zone.mockReturnValue({ ...original, timeZone: 'Asia/Shanghai' })
    const nextPlan = captureMigrationTimeContext()
    expect(nextPlan.browserTimeZone).toBe('Asia/Shanghai')
    expect(JSON.parse(JSON.stringify(firstPlan)).browserTimeZone).toBe('America/New_York')
    expect(Reflect.set(firstPlan, 'browserTimeZone', nextPlan.browserTimeZone)).toBe(false)
    expect(firstPlan.browserTimeZone).toBe('America/New_York')
  })

  it('无法读取时区时不回退到UTC或本机服务器时区', () => {
    const original = Intl.DateTimeFormat().resolvedOptions()
    vi.spyOn(Intl.DateTimeFormat.prototype, 'resolvedOptions').mockReturnValue({
      ...original,
      timeZone: '',
    })
    expect(captureMigrationTimeContext).toThrow('无法读取浏览器时区')
  })
})
