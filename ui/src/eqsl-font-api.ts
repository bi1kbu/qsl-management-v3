import { axiosInstance } from '@halo-dev/api-client'

const path = '/apis/console.api.qsl.halo.run/v1alpha1/eqsl-fonts'

export interface EqslFont {
  id: string
  label: string
  family: string
  size: number
  enabled: boolean
  createdAt: string | null
  auditPending: boolean
  builtIn: boolean
}

export const eqslFontApi = {
  async list() {
    return (await axiosInstance.get<EqslFont[]>(path)).data
  },
  async upload(file: File) {
    return (
      await axiosInstance.post<EqslFont>(path, file, {
        headers: { 'Content-Type': 'application/octet-stream' },
      })
    ).data
  },
  async disable(id: string) {
    return (await axiosInstance.post<EqslFont>(`${path}/${encodeURIComponent(id)}/disable`)).data
  },
  async retryAudit(id: string) {
    return (await axiosInstance.post<EqslFont>(`${path}/${encodeURIComponent(id)}/retry-audit`))
      .data
  },
}
