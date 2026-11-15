import { expect, it } from 'vitest'
import {
  emptyEyeballFields,
  emptyOfflineExchange,
  eyeballFormErrors,
  eyeballOccasionErrors,
  eyeballCardType,
} from './eyeball-form'
const valid = () => ({
  ...emptyEyeballFields('BI1KBU/P'),
  call: 'JA1ABC',
  exchangeDate: '2026-10-26',
  exchangeTime: '23:59',
})
it('眼球录入要求双方完整呼号和UTC日期时间，地点留言可空，不借用QSO必填规则', () => {
  expect(eyeballFormErrors(valid())).toEqual([])
  expect(eyeballFormErrors({ ...valid(), location: null, message: null })).toEqual([])
  expect(eyeballFormErrors({ ...valid(), stationCallsign: ' ', call: '' })).toHaveLength(2)
})
it('交换时间保留分钟或秒精度，拒绝不存在的日期、缺项和越界时间', () => {
  expect(eyeballFormErrors({ ...valid(), exchangeTime: '00:00:59' })).toEqual([])
  expect(eyeballFormErrors({ ...valid(), exchangeDate: '2028-02-29' })).toEqual([])
  for (const exchangeDate of ['', '2026-02-29', '2026-04-31', '0000-01-01']) {
    expect(eyeballFormErrors({ ...valid(), exchangeDate })).toHaveLength(1)
  }
  for (const exchangeTime of ['', '24:00', '12:60', '23:59:60', '9:30']) {
    expect(eyeballFormErrors({ ...valid(), exchangeTime })).toHaveLength(1)
  }
})

it('读取空值历史资料时仍提示全部必填缺项，不抛异常或补默认值', () => {
  const fields = {
    ...valid(),
    stationCallsign: null,
    call: null,
    exchangeDate: null,
    exchangeTime: null,
  }
  expect(eyeballFormErrors(fields)).toEqual([
    '请填写我方完整呼号。',
    '请填写对方完整呼号。',
    '请填写有效的交换日期和时间（UTC），时间支持 HH:mm 或 HH:mm:ss。',
  ])
  expect(fields.stationCallsign).toBeNull()
  expect(fields.exchangeDate).toBeNull()
  expect(eyeballFormErrors({ ...valid(), exchangeTime: null })).toHaveLength(1)
})

it('线下登记默认双方给卡未知；场合必填但线上不要求场合', () => {
  expect(emptyOfflineExchange()).toEqual({
    occasion: '',
    ownGiving: 'UNKNOWN',
    partnerGiving: 'UNKNOWN',
    note: '',
  })
  expect(eyeballOccasionErrors('OFFLINE', ' ')).toEqual(['请填写交换场合名称。'])
  expect(eyeballOccasionErrors('OFFLINE', '北京线下交流')).toEqual([])
  expect(eyeballOccasionErrors('ONLINE', null)).toEqual([])
  expect(eyeballCardType('OFFLINE')).toBe('EYEBALL_OFFLINE')
  expect(eyeballCardType('ONLINE')).toBe('EYEBALL_ONLINE')
})
