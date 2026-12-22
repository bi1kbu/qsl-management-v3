import type { CallsignInstance, ProfileInput } from './api'

export function profileToForm(
  instance: Pick<CallsignInstance, 'callsign' | 'profile'>,
): ProfileInput {
  return {
    callsign: instance.callsign,
    grid: instance.profile.grid ?? '',
    addressLine1: instance.profile.addressLine1 ?? '',
    addressLine2: instance.profile.addressLine2 ?? '',
    recipient: instance.profile.recipient ?? '',
    postalCode: instance.profile.postalCode ?? '',
    country: instance.profile.country ?? '',
    phone: instance.profile.phone ?? '',
    email: instance.profile.email ?? '',
    addressLine1En: instance.profile.addressLine1En ?? '',
    addressLine2En: instance.profile.addressLine2En ?? '',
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
    addressLine1: 'addressLine1',
    addressLine2: 'addressLine2',
    country: 'country',
    postalCode: 'postalCode',
    phone: 'phone',
    email: 'email',
  },
  {
    id: 'en',
    title: '英文收件资料',
    recipient: 'recipientEn',
    addressLine1: 'addressLine1En',
    addressLine2: 'addressLine2En',
    country: 'countryEn',
    postalCode: 'postalCodeEn',
    phone: 'phoneEn',
    email: 'emailEn',
  },
] as const
