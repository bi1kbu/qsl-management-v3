import { describe, expect, it } from 'vitest'
import { emptyQso, qsoFormErrors } from './qso-form'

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
