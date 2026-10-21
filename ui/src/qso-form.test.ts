import { describe, expect, it } from 'vitest'
import type { Qso } from './api'
import { emptyQso, qsoFormErrors, qsoToForm } from './qso-form'

const valid = () => ({
  ...emptyQso('BI1KBU/P'),
  call: 'BA1ABC',
  qsoDate: '2026-10-17',
  timeOn: '12:34',
  mode: 'SSB',
  band: '20m',
  myCity: '北京',
  address: '上海市邮寄地址',
})

describe('正常新增通联的表单反馈', () => {
  it('仅波段、分钟精度及对方仅邮寄地址允许提交，原始内容不被补造', () => {
    const input = valid()
    expect(qsoFormErrors(input)).toEqual([])
    expect(input.freq).toBe('')
    expect(input.timeOn).toBe('12:34')
    expect(input.qth).toBe('')
  })
  it('双侧分别至少填写一项位置', () => {
    expect(qsoFormErrors({ ...valid(), myCity: '' })).toContain(
      '我方位置至少填写通联地点（城市）或网格中的一项。',
    )
    expect(qsoFormErrors({ ...valid(), address: '' })).toContain(
      '对方位置至少填写通联地点、邮寄地址或网格中的一项。',
    )
  })
  it.each(['24:00', '12:60', '12:34:60', '12:3'])('拒绝错误UTC时间 %s', (timeOn) => {
    expect(qsoFormErrors({ ...valid(), timeOn })).not.toEqual([])
  })
  it('秒精度与仅频率可提交；缺少频率和波段、零或非十进制频率给出反馈', () => {
    expect(qsoFormErrors({ ...valid(), timeOn: '23:59:59', band: '', freq: '14.250' })).toEqual([])
    expect(qsoFormErrors({ ...valid(), band: '' })).toContain('波段与频率至少填写一项。')
    for (const freq of ['0', '-1', '1e2', 'unknown']) {
      expect(qsoFormErrors({ ...valid(), freq })).toContain('频率应为大于 0 的十进制数，单位 MHz。')
    }
  })
})

describe('已保存 QSO 回填表单', () => {
  const saved = (): Qso => ({
    ...valid(),
    qsoId: 'qso-1',
    callsignId: 'instance-1',
    activityId: 'activity-1',
    activityName: null,
    createdBy: 'operator-1',
    createdAt: '2026-10-17T12:35:01Z',
    version: 1,
    updatedBy: 'operator-1',
    updatedAt: '2026-10-17T12:35:01Z',
    auditPending: false,
    referencePending: false,
    referenceWarnings: [],
    contactProfileId: null,
    freq: null,
    myGridsquare: null,
    qth: null,
    gridsquare: null,
  })

  it('真实 API 空值回填为空输入，保留已知资料且可按原规则校验', () => {
    const input = qsoToForm(saved())
    expect(input).toEqual(valid())
    expect(qsoFormErrors(input)).toEqual([])
  })

  it('所有可空字段只转换为空输入，不用当前资料补造通联事实', () => {
    const input = qsoToForm({
      ...saved(),
      band: null,
      myCity: null,
      address: null,
      callSubject: null,
      myRig: null,
      myAntenna: null,
      myFeedline: null,
      txPwr: null,
      rig: null,
      antenna: null,
      feedline: null,
      rxPwr: null,
    })
    expect(input.band).toBe('')
    expect(input.freq).toBe('')
    expect(input.myCity).toBe('')
    expect(input.myGridsquare).toBe('')
    expect(input.qth).toBe('')
    expect(input.address).toBe('')
    expect(input.gridsquare).toBe('')
    for (const field of [
      'callSubject',
      'myRig',
      'myAntenna',
      'myFeedline',
      'txPwr',
      'rig',
      'antenna',
      'feedline',
      'rxPwr',
    ] as const) {
      expect(input[field]).toBe('')
    }
  })

  it.each(['23:59', '23:59:00', '23:59:42'])('原样回填 UTC 及已知精度 %s', (timeOn) => {
    const input = qsoToForm({ ...saved(), qsoDate: '2026-12-31', timeOn, freq: '14.250' })
    expect(input.qsoDate).toBe('2026-12-31')
    expect(input.timeOn).toBe(timeOn)
    expect(input.freq).toBe('14.250')
  })

  it('完整呼号及中文保留原文，修改表单不会篡改读取记录或携带身份字段', () => {
    const record = Object.freeze({ ...saved(), stationCallsign: 'BI1KBU/MM', call: 'BA1ABC/P' })
    const before = { ...record }
    const input = qsoToForm(record)
    expect(input.stationCallsign).toBe('BI1KBU/MM')
    expect(input.call).toBe('BA1ABC/P')
    expect(input.myCity).toBe('北京')
    expect(input.address).toBe('上海市邮寄地址')
    expect(input).not.toHaveProperty('qsoId')
    expect(input).not.toHaveProperty('callsignId')
    expect(input).not.toHaveProperty('activityId')
    expect(input).not.toHaveProperty('createdBy')
    input.call = 'BA2DEF'
    input.address = ''
    expect(record).toEqual(before)
  })
})

describe('双方设备和功率', () => {
  it('未知留空、零功率有效且不改变原始输入', () => {
    const input = { ...valid(), txPwr: '0', rxPwr: '0.0', rig: '自制电台', myAntenna: '自制天线' }
    expect(qsoFormErrors(input)).toEqual([])
    expect(qsoToForm(input)).toEqual(input)
  })
  it.each(['-1', '1e2', 'unknown', '1 W'])('拒绝非标准功率 %s', (value) => {
    expect(qsoFormErrors({ ...valid(), txPwr: value })).toContain(
      '我方发射功率应为大于或等于 0 的十进制数，单位 W；未知请留空。',
    )
    expect(qsoFormErrors({ ...valid(), rxPwr: value })).toContain(
      '对方发射功率应为大于或等于 0 的十进制数，单位 W；未知请留空。',
    )
  })
})
