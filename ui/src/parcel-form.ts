import type { Card } from './card-api'
import type { PostalContact } from './parcel-api'

interface ParcelAddressCandidate {
  address: string
  qsoIds: string[]
}

export function parcelAddressCandidates(card: {
  eyeball?: Card['eyeball']
  qsoSnapshots: Pick<Card['qsoSnapshots'][number], 'address' | 'qsoId'>[]
}) {
  if (card.eyeball) return []
  const addresses = new Map<string, ParcelAddressCandidate>()
  for (const snapshot of card.qsoSnapshots) {
    const address = (snapshot.address ?? '').trim()
    if (!address) continue
    const candidate = addresses.get(address)
    if (candidate) candidate.qsoIds.push(snapshot.qsoId)
    else addresses.set(address, { address, qsoIds: [snapshot.qsoId] })
  }

  return [...addresses.values()]
}

export function emptyPostalContact(): PostalContact {
  return {
    recipient: '',
    addressLine1: null,
    addressLine2: '',
    postalCode: null,
    country: null,
    phone: null,
    email: null,
  }
}

export function postalContact(value: PostalContact): PostalContact {
  return {
    recipient: value.recipient,
    addressLine1: value.addressLine1 || null,
    addressLine2: value.addressLine2,
    postalCode: value.postalCode || null,
    country: value.country || null,
    phone: value.phone || null,
    email: value.email || null,
  }
}
