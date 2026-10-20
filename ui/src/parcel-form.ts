import type { PostalContact } from './parcel-api'

/** Only the unambiguous suffix forms agreed for packing are suggested. */
export function recipientCallsignSuggestion(fullCallsign: string): string {
  const value = fullCallsign.trim().toUpperCase()
  if (!value.includes('/')) return value
  const parts = value.split('/')
  return parts.length === 2 && /^(P|M|MM|AM|QRP)$/.test(parts[1] ?? '') ? (parts[0] ?? '') : ''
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
