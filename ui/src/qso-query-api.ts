import { axiosInstance } from '@halo-dev/api-client'
import type { Qso, QsoPage } from './api'

const qsosPath = (callsignId: string) =>
  `/apis/console.api.qsl.halo.run/v1alpha1/instances/${encodeURIComponent(callsignId)}/qsos`

export const qsoQueryApi = {
  async list(callsignId: string, params: ReturnType<typeof import('./qso-query').qsoRequest>) {
    const response = await axiosInstance.get<QsoPage>(qsosPath(callsignId), { params })
    return response.data
  },
  async deleted(callsignId: string, params: ReturnType<typeof import('./qso-query').qsoRequest>) {
    const response = await axiosInstance.get<QsoPage>(`${qsosPath(callsignId)}/deleted`, { params })
    return response.data
  },
  async allowCard(callsignId: string, qso: Qso) {
    const response = await axiosInstance.post<Qso>(
      `${qsosPath(callsignId)}/${encodeURIComponent(qso.qsoId)}/allow-card`,
      { version: qso.version },
    )
    return response.data
  },
  async softDelete(callsignId: string, qso: Qso) {
    const response = await axiosInstance.post<Qso>(
      `${qsosPath(callsignId)}/${encodeURIComponent(qso.qsoId)}/soft-delete`,
      { version: qso.version },
    )
    return response.data
  },
  async changeActivity(callsignId: string, qso: Qso, activityId: string) {
    const response = await axiosInstance.post<Qso>(
      `${qsosPath(callsignId)}/${encodeURIComponent(qso.qsoId)}/change-activity`,
      { version: qso.version, activityId },
    )
    return response.data
  },
}
