import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

const storageKey = 'qsl-management.time-display'
let stored: Map<string, string>

beforeEach(() => {
  vi.resetModules()
  stored = new Map()
  vi.stubGlobal('localStorage', {
    getItem: (key: string) => stored.get(key) ?? null,
    setItem: (key: string, value: string) => stored.set(key, value),
  })
})

afterEach(() => vi.unstubAllGlobals())

describe('插件时间显示偏好', () => {
  it('首次默认 UTC，各页面共享切换且不改变浏览器时区', async () => {
    const { useTimeDisplay } = await import('./use-time-display')
    const before = Intl.DateTimeFormat().resolvedOptions().timeZone
    const team = useTimeDisplay()
    const contacts = useTimeDisplay()
    expect(team.mode.value).toBe('utc')
    expect(team.timeZone.value).toBe('UTC')
    team.setMode('local')
    expect(contacts.mode.value).toBe('local')
    expect(contacts.timeZone.value).toBe(before)
    expect(contacts.label.value).toBe(`本地 · ${before}`)
    expect([...stored]).toEqual([[storageKey, 'local']])
    contacts.setMode('utc')
    expect(team.mode.value).toBe('utc')
    expect([...stored]).toEqual([[storageKey, 'utc']])
    expect(Intl.DateTimeFormat().resolvedOptions().timeZone).toBe(before)
  })

  it.each(['local', 'utc'] as const)('刷新后恢复已选 %s，仅记显示模式', async (selected) => {
    const first = await import('./use-time-display')
    first.useTimeDisplay().setMode(selected)
    vi.resetModules()
    const refreshed = await import('./use-time-display')
    expect(refreshed.useTimeDisplay().mode.value).toBe(selected)
    expect([...stored]).toEqual([[storageKey, selected]])
  })

  it('未知存储值回到 UTC，不成为额外显示模式', async () => {
    stored.set(storageKey, 'Asia/Shanghai')
    const { useTimeDisplay } = await import('./use-time-display')
    expect(useTimeDisplay().mode.value).toBe('utc')
    expect(useTimeDisplay().timeZone.value).toBe('UTC')
  })

  it('浏览器拒绝读取偏好时以 UTC 启动', async () => {
    vi.stubGlobal('localStorage', {
      getItem: () => {
        throw new DOMException('Storage blocked', 'SecurityError')
      },
    })
    const { useTimeDisplay } = await import('./use-time-display')
    expect(useTimeDisplay().mode.value).toBe('utc')
  })

  it('偏好保存失败仍能切换当前各页面的显示', async () => {
    vi.stubGlobal('localStorage', {
      getItem: () => null,
      setItem: () => {
        throw new DOMException('Storage full', 'QuotaExceededError')
      },
    })
    const { useTimeDisplay } = await import('./use-time-display')
    const team = useTimeDisplay()
    const contacts = useTimeDisplay()
    expect(() => team.setMode('local')).not.toThrow()
    expect(contacts.mode.value).toBe('local')
    expect(contacts.timeZone.value).toBe(Intl.DateTimeFormat().resolvedOptions().timeZone)
  })
})
