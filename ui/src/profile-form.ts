import type { CallsignInstance, ProfileInput } from './api'

export function profileToForm(
  instance: Pick<CallsignInstance, 'callsign' | 'profile'>,
): ProfileInput {
  return {
    callsign: instance.callsign,
    grid: instance.profile.grid ?? '',
    address: instance.profile.address ?? '',
    recipient: instance.profile.recipient ?? '',
    postalCode: instance.profile.postalCode ?? '',
    country: instance.profile.country ?? '',
    phone: instance.profile.phone ?? '',
    email: instance.profile.email ?? '',
    addressEn: instance.profile.addressEn ?? '',
    recipientEn: instance.profile.recipientEn ?? '',
    postalCodeEn: instance.profile.postalCodeEn ?? '',
    countryEn: instance.profile.countryEn ?? '',
    phoneEn: instance.profile.phoneEn ?? '',
    emailEn: instance.profile.emailEn ?? '',
  }
}

export const profileAddressSections = [
  {
    id: 'zh',
    title: '中文收件资料',
    recipient: 'recipient',
    address: 'address',
    country: 'country',
    postalCode: 'postalCode',
    phone: 'phone',
    email: 'email',
  },
  {
    id: 'en',
    title: '英文收件资料',
    recipient: 'recipientEn',
    address: 'addressEn',
    country: 'countryEn',
    postalCode: 'postalCodeEn',
    phone: 'phoneEn',
    email: 'emailEn',
  },
] as const
