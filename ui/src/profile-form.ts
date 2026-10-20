import type { CallsignInstance, ProfileInput } from './api'

export function profileToForm(instance: CallsignInstance): ProfileInput {
  return {
    callsign: instance.callsign,
    grid: instance.profile.grid ?? '',
    address: instance.profile.address ?? '',
    recipient: instance.profile.recipient ?? '',
    postalCode: instance.profile.postalCode ?? '',
    country: instance.profile.country ?? '',
    phone: instance.profile.phone ?? '',
    email: instance.profile.email ?? '',
  }
}
