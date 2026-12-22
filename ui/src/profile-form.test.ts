import { expect, it } from 'vitest'
import { profileToForm } from './profile-form'
import type { CallsignProfile } from './api'

const profile: CallsignProfile = {
  grid: 'OM89AA',
  addressLine1: '北京市海淀区',
  addressLine2: '中文地址',
  recipient: '中文收件人',
  postalCode: '100000',
  country: '中国',
  phone: '+86 123',
  email: 'zh@example.test',
  addressLine1En: 'Haidian, Beijing',
  addressLine2En: 'English address',
  recipientEn: 'English recipient',
  postalCodeEn: 'EN123',
  countryEn: 'English country',
  phoneEn: '+44 456',
  emailEn: 'en@example.test',
}

it('keeps both complete mailing sets separate when reading and editing', () => {
  const original = JSON.stringify(profile)
  const form = profileToForm({ callsign: 'BA1ABC', profile })
  expect(form).toEqual({ callsign: 'BA1ABC', ...profile })
  form.addressLine1En = ''
  form.addressLine2En = ''
  form.phoneEn = '+44 999'
  expect(form.addressLine1).toBe('北京市海淀区')
  expect(form.addressLine2).toBe('中文地址')
  expect(form.phone).toBe('+86 123')
  expect(JSON.stringify(profile)).toBe(original)
})

it('does not copy Chinese fields into missing English fields or translate them', () => {
  const form = profileToForm({
    callsign: 'BA1ABC',
    profile: {
      ...profile,
      addressLine1En: null,
      addressLine2En: null,
      recipientEn: null,
      postalCodeEn: null,
      countryEn: null,
      phoneEn: null,
      emailEn: null,
    },
  })
  expect(form.addressLine1En).toBe('')
  expect(form.addressLine2En).toBe('')
  expect(form.recipientEn).toBe('')
  expect(form.postalCodeEn).toBe('')
  expect(form.countryEn).toBe('')
  expect(form.phoneEn).toBe('')
  expect(form.emailEn).toBe('')
  expect(form.email).toBe('zh@example.test')
})
