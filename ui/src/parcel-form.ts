import type { Card } from './card-api'
import type { PostalContact } from './parcel-api'

/** Only the unambiguous suffix forms agreed for packing are suggested. */
export function recipientCallsignSuggestion(fullCallsign: string): string {
  const value = fullCallsign.trim().toUpperCase()
  if (!value.includes('/')) return value
  const parts = value.split('/')
  return parts.length === 2 && /^(P|M|MM|AM|QRP)$/.test(parts[1] ?? '') ? (parts[0] ?? '') : ''
}

export interface ParcelQsoSnapshotHint {
  qsoId: string
  call: string | null
  address: string | null
}

export interface ParcelAddressCandidate {
  address: string
  qsoIds: string[]
}

export function parcelQsoHints(snapshots: ParcelQsoSnapshotHint[]) {
  const calls = snapshots.map(({ call }) => (call ?? '').trim())
  const hasMissingCall = calls.length === 0 || calls.some((call) => !call)
  const distinctCalls = new Set(calls.filter(Boolean).map((call) => call.toUpperCase()))
  const callsignStatus = hasMissingCall
    ? 'MISSING'
    : distinctCalls.size > 1
      ? 'MIXED'
      : 'CONSISTENT'
  const fullCallsign = callsignStatus === 'CONSISTENT' ? (calls[0] ?? '') : ''

  const addresses = new Map<string, ParcelAddressCandidate>()
  for (const snapshot of snapshots) {
    const address = (snapshot.address ?? '').trim()
    if (!address) continue
    const candidate = addresses.get(address)
    if (candidate) candidate.qsoIds.push(snapshot.qsoId)
    else addresses.set(address, { address, qsoIds: [snapshot.qsoId] })
  }

  return {
    callsignStatus,
    fullCallsign,
    recipientCallsign: fullCallsign ? recipientCallsignSuggestion(fullCallsign) : '',
    addressCandidates: [...addresses.values()],
  }
}

export function parcelCardHints(card: Pick<Card, 'type' | 'eyeball' | 'qsoSnapshots'>) {
  if (card.type === 'EYEBALL_ONLINE' && card.eyeball) {
    const fullCallsign = (card.eyeball.fields.call ?? '').trim()
    return {
      callsignStatus: fullCallsign ? 'CONSISTENT' : 'MISSING',
      fullCallsign,
      recipientCallsign: recipientCallsignSuggestion(fullCallsign),
      addressCandidates: [],
    }
  }
  return parcelQsoHints(card.qsoSnapshots)
}

export function emptyPostalContact(): PostalContact {
  return {
    recipient: '',
    address: '',
    postalCode: null,
    country: null,
    phone: null,
    email: null,
  }
}

export function postalContact(value: PostalContact): PostalContact {
  return {
    recipient: value.recipient,
    address: value.address,
    postalCode: value.postalCode || null,
    country: value.country || null,
    phone: value.phone || null,
    email: value.email || null,
  }
}
