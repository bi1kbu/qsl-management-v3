import { afterEach, expect, it, vi } from 'vitest'

afterEach(() => {
  vi.unstubAllGlobals()
  vi.resetModules()
})

it('shares the selection across views and restores it on reload in the same tab', async () => {
  const data = new Map<string, string>()
  vi.stubGlobal('sessionStorage', {
    getItem: (key: string) => data.get(key) ?? null,
    setItem: (key: string, value: string) => data.set(key, value),
  })
  const { useLiveUpdatePreference } = await import('./use-live-update-preference')
  const first = useLiveUpdatePreference()
  expect(first.enabled.value).toBe(false)
  first.setEnabled(true)
  expect(useLiveUpdatePreference().enabled.value).toBe(true)

  vi.resetModules()
  const restored = (await import('./use-live-update-preference')).useLiveUpdatePreference()
  expect(restored.enabled.value).toBe(true)
  restored.setEnabled(false)

  vi.resetModules()
  expect(
    (await import('./use-live-update-preference')).useLiveUpdatePreference().enabled.value,
  ).toBe(false)
})
