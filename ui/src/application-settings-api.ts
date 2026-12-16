import { axiosInstance } from '@halo-dev/api-client'

const base = '/apis/console.api.qsl.halo.run/v1alpha1'
const path = (id: string) => `${base}/instances/${encodeURIComponent(id)}/application-settings`
export type ApplicationReviewMode = 'MANUAL' | 'AUTO_APPROVE'

export interface ApplicationSettings {
  callsignId: string
  version: number
  eyeballEnabled: boolean
  qslEnabled: boolean
  publicQueryEnabled: boolean
  maxEyeballDesigns: number
  verifyEmailEnabled: boolean
  eyeballReviewMode: ApplicationReviewMode
  qslReviewMode: ApplicationReviewMode
  cooldownMinutes: number
  notifyStationOnAutoApproval: boolean
  auditPending: boolean
}
export interface ApplicationSiteSettings {
  version: number
  defaultCallsignId: string | null
  effectiveCallsignId: string | null
  automatic: boolean
  auditPending: boolean
}
export const applicationSettingsApi = {
  async get(id: string) {
    return (await axiosInstance.get<ApplicationSettings>(path(id))).data
  },
  async save(
    id: string,
    input: Pick<
      ApplicationSettings,
      | 'version'
      | 'eyeballEnabled'
      | 'qslEnabled'
      | 'maxEyeballDesigns'
      | 'verifyEmailEnabled'
      | 'publicQueryEnabled'
      | 'eyeballReviewMode'
      | 'qslReviewMode'
      | 'cooldownMinutes'
      | 'notifyStationOnAutoApproval'
    >,
  ) {
    return (await axiosInstance.put<ApplicationSettings>(path(id), input)).data
  },
  async retry(id: string) {
    return (await axiosInstance.post<ApplicationSettings>(`${path(id)}/retry-audit`)).data
  },
  async site() {
    return (await axiosInstance.get<ApplicationSiteSettings>(`${base}/application-site-settings`))
      .data
  },
  async saveSite(version: number, defaultCallsignId: string) {
    return (
      await axiosInstance.put<ApplicationSiteSettings>(`${base}/application-site-settings`, {
        version,
        defaultCallsignId,
      })
    ).data
  },
  async retrySite() {
    return (
      await axiosInstance.post<ApplicationSiteSettings>(
        `${base}/application-site-settings/retry-audit`,
      )
    ).data
  },
}
