import { axiosInstance } from '@halo-dev/api-client'

const base = '/apis/console.api.qsl.halo.run/v1alpha1'
const path = (callsignId: string | null) =>
  callsignId === null
    ? `${base}/grid-map-site-settings`
    : `${base}/instances/${encodeURIComponent(callsignId)}/grid-map-settings`

interface InstanceSettings {
  version: number
  enabled: boolean
  canManage: boolean
  auditPending: boolean
}
interface SiteSettings {
  version: number
  showCallsigns: boolean
  auditPending: boolean
}

// 两个不同权限的设置在编辑器中共用单个开关，写入仍使用各自的接口字段。
export interface GridMapSettings {
  version: number
  value: boolean
  canManage: boolean
  auditPending: boolean
}
function view(value: InstanceSettings | SiteSettings): GridMapSettings {
  return 'enabled' in value
    ? {
        version: value.version,
        value: value.enabled,
        canManage: value.canManage,
        auditPending: value.auditPending,
      }
    : {
        version: value.version,
        value: value.showCallsigns,
        canManage: true,
        auditPending: value.auditPending,
      }
}
export const gridMapSettingsApi = {
  async get(callsignId: string | null) {
    const result = await axiosInstance.get<InstanceSettings | SiteSettings>(path(callsignId))
    return view(result.data)
  },
  async save(callsignId: string | null, version: number, value: boolean) {
    const input =
      callsignId === null ? { version, showCallsigns: value } : { version, enabled: value }
    const result = await axiosInstance.put<InstanceSettings | SiteSettings>(path(callsignId), input)
    return view(result.data)
  },
  async retry(callsignId: string | null) {
    const result = await axiosInstance.post<InstanceSettings | SiteSettings>(
      `${path(callsignId)}/retry-audit`,
    )
    return view(result.data)
  },
}

export function gridMapPath(consoleBase: string, callsign?: string) {
  const prefix = consoleBase.replace(/\/$/, '').replace(/\/console$/, '')
  const segment = callsign?.trim().toLowerCase()
  return `${prefix}/gridmap${segment ? `/${encodeURIComponent(segment)}` : ''}`
}
