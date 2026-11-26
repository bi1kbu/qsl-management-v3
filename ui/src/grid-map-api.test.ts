import { describe, expect, it, vi } from 'vitest'
import { axiosInstance } from '@halo-dev/api-client'
import { gridMapPath, gridMapSettingsApi } from './grid-map-api'

vi.mock('@halo-dev/api-client', () => ({
  axiosInstance: { get: vi.fn(), put: vi.fn(), post: vi.fn() },
}))

describe('地图链接与设置接口', () => {
  it('从后台部署路径得到呼号、全站与默认入口，保持上下文前缀', () => {
    expect(gridMapPath('/console', ' BI1KBU ')).toBe('/gridmap/bi1kbu')
    expect(gridMapPath('/halo/console/', 'all')).toBe('/halo/gridmap/all')
    expect(gridMapPath('/halo/console')).toBe('/halo/gridmap')
    expect(gridMapPath('/console', 'X?callsign=all')).toBe('/gridmap/x%3Fcallsign%3Dall')
  })

  it('实例开放与全站呼号显示写入不同字段，并沿用各自读取版本', async () => {
    vi.mocked(axiosInstance.put).mockResolvedValueOnce({
      data: { version: 12, enabled: false, canManage: true, auditPending: false },
    })
    expect(await gridMapSettingsApi.save('instance-a', 10, false)).toEqual({
      version: 12,
      value: false,
      canManage: true,
      auditPending: false,
    })
    expect(axiosInstance.put).toHaveBeenLastCalledWith(
      '/apis/console.api.qsl.halo.run/v1alpha1/instances/instance-a/grid-map-settings',
      { version: 10, enabled: false },
    )
    vi.mocked(axiosInstance.put).mockResolvedValueOnce({
      data: { version: 4, showCallsigns: true, auditPending: false },
    })
    expect(await gridMapSettingsApi.save(null, 2, true)).toEqual({
      version: 4,
      value: true,
      canManage: true,
      auditPending: false,
    })
    expect(axiosInstance.put).toHaveBeenLastCalledWith(
      '/apis/console.api.qsl.halo.run/v1alpha1/grid-map-site-settings',
      { version: 2, showCallsigns: true },
    )
  })
})
