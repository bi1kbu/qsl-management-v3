import { axiosInstance } from '@halo-dev/api-client'

export interface CardFlowReport {
  from: string
  to: string
  months: { month: string; sent: number; received: number }[]
  unknownSentDate: number
  unknownReceivedDate: number
}

export async function readCardFlowReport(callsignId: string, from?: string, to?: string) {
  const { data } = await axiosInstance.get<CardFlowReport>(
    `/apis/console.api.qsl.halo.run/v1alpha1/instances/${encodeURIComponent(callsignId)}/card-flow-report`,
    { params: { from, to } },
  )
  return data
}
