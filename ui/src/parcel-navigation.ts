import type { LocationQuery } from 'vue-router'
import type { ParcelFilters } from './parcel-api'

export function parcelFilters(query: LocationQuery, crossInstance = false): ParcelFilters {
  const value = (key: string) =>
    typeof query[key] === 'string' ? (query[key] as string) : undefined
  return {
    ...(crossInstance && value('senderId') ? { senderId: value('senderId') } : {}),
    keyword: value('keyword'),
    recipientCallsign: value('recipientCallsign'),
    route:
      value('route') === 'DIRECT' || value('route') === 'BUREAU'
        ? (value('route') as 'DIRECT' | 'BUREAU')
        : undefined,
    dispatched:
      value('dispatched') === 'true' ? true : value('dispatched') === 'false' ? false : undefined,
    received: ['NONE', 'PARTIAL', 'ALL'].includes(value('received') || '')
      ? value('received')
      : undefined,
    from: value('from'),
    to: value('to'),
  }
}
export function parcelListQuery(query: LocationQuery, callsignId?: string) {
  const result: Record<string, string> = {}
  if (callsignId) result.callsignId = callsignId
  for (const key of [
    'page',
    'idOrder',
    'pending',
    'keyword',
    'senderId',
    'recipientCallsign',
    'route',
    'dispatched',
    'received',
    'from',
    'to',
  ]) {
    if (typeof query[key] === 'string' && query[key]) result[key] = query[key]
  }
  return result
}
