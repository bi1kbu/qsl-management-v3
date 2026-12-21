import { describe, expect, it } from 'vitest'
import type { Qso } from './api'
import { emptyQso, qsoFormErrors, qsoMissingFields, qsoToForm } from './qso-form'
import { formatFieldValue, formatPower } from './power'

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
  it.each(['REGULAR', 'CONTEST'] as const)('%s 只要求对方呼号、UTC日期时间、频率和模式', (mode) => {
    const input = {
      ...valid(),
      myCity: '',
      address: '',
      stationCallsign: '',
      band: '',
      freq: '14.250',
    }
    expect(qsoFormErrors(input, false, mode)).toEqual([])
    expect(qsoFormErrors({ ...input, freq: '', band: '20m' }, false, mode)).toEqual([
      '请填写频率（MHz）。',
    ])
    expect(qsoFormErrors({ ...input, call: '' }, false, mode)).toContain('请填写对方完整呼号。')
  })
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
    deleted: false,
    cardSuppressed: false,
    cardSuppressionPending: false,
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
    importOrigin: null,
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

  it('历史日期或时间未知时以空值回填表单', () => {
    const input = qsoToForm({ ...saved(), qsoDate: null, timeOn: null })
    expect(input.qsoDate).toBe('')
    expect(input.timeOn).toBe('')
  })

  it('历史呼号或模式未知时安全回填且保留手工必填提示', () => {
    const input = qsoToForm({
      ...saved(),
      stationCallsign: null,
      call: null,
      mode: null,
      qsoDate: null,
      timeOn: null,
    })

    expect(input.stationCallsign).toBe('')
    expect(input.call).toBe('')
    expect(input.mode).toBe('')
    expect(qsoFormErrors(input)).toEqual(
      expect.arrayContaining([
        '请填写本次我方完整呼号。',
        '请填写对方完整呼号。',
        '请填写通联日期（UTC）。',
        '开始时间请填写有效的 UTC 小时和分钟。',
        '请填写通联模式。',
      ]),
    )
    expect(qsoFormErrors(input, true)).toEqual([])
    expect(qsoFormErrors({ ...input, qsoDate: 'not-a-date' }, true)).toContain(
      '请填写通联日期（UTC）。',
    )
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

  it('扩展字段独立回填，修改嵌套表单不会改写已保存记录', () => {
    const record = {
      ...saved(),
      details: {
        qsoDateOff: '2026-10-17',
        timeOff: '12:45:30',
        freqRx: '14.251',
        bandRx: '20m',
        myCityIntl: 'Beijing',
      },
    }

    const input = qsoToForm(record)

    expect(input.details).toEqual(record.details)
    expect(input.details).not.toBe(record.details)
    input.details!.timeOff = '12:46'
    expect(record.details.timeOff).toBe('12:45:30')
  })

  it('国际来源位置字段可满足双方最低位置资料要求', () => {
    expect(
      qsoFormErrors({
        ...valid(),
        myCity: '',
        myGridsquare: '',
        details: { myCityIntl: 'Beijing' },
      }),
    ).toEqual([])

    for (const details of [{ qthIntl: 'Shanghai' }, { addressIntl: 'Shanghai postal address' }]) {
      expect(
        qsoFormErrors({
          ...valid(),
          qth: '',
          gridsquare: '',
          address: '',
          details,
        }),
      ).toEqual([])
    }
  })

  it('完整回填可编辑字段并排除记录、实例和活动身份字段', () => {
    const input = qsoToForm({
      ...saved(),
      details: { qsoDateOff: '2026-10-17', timeOff: '12:45', rstSent: '59' },
    })

    expect(input).toMatchObject({
      stationCallsign: 'BI1KBU/P',
      call: 'BA1ABC',
      callSubject: '',
      qsoDate: '2026-10-17',
      timeOn: '12:34',
      mode: 'SSB',
      band: '20m',
      freq: '',
      myCity: '北京',
      myGridsquare: '',
      qth: '',
      address: '上海市邮寄地址',
      gridsquare: '',
      details: { qsoDateOff: '2026-10-17', timeOff: '12:45', rstSent: '59' },
      confirmFrequencyConflict: false,
    })
    for (const identityField of [
      'qsoId',
      'callsignId',
      'activityId',
      'activityName',
      'createdBy',
      'createdAt',
      'version',
      'updatedBy',
      'updatedAt',
      'deleted',
      'auditPending',
      'contactProfileId',
    ]) {
      expect(input).not.toHaveProperty(identityField)
    }
  })
})

describe('双方设备和功率', () => {
  it('未知留空、零功率有效且不改变原始输入', () => {
    const input = { ...valid(), txPwr: '0', rxPwr: '0.0', rig: '自制电台', myAntenna: '自制天线' }
    expect(qsoFormErrors(input)).toEqual([])
    expect(qsoToForm(input)).toEqual(input)
  })
  it.each(['H', 'M', 'L', 'h', 'm', 'l'])('保留功率档位 %s，详情与合并不拼接瓦数', (value) => {
    const input = { ...valid(), txPwr: value, rxPwr: value }
    expect(qsoFormErrors(input)).toEqual([])
    expect(qsoToForm(input)).toEqual(input)
    expect(formatPower(value)).toBe(`${value.toUpperCase()} 档`)
    expect(formatFieldValue('rxPwr', value)).toBe(`${value.toUpperCase()} 档`)
  })
  it('区分未知功率、零瓦、非整数瓦数和无关字段', () => {
    expect(formatPower(null)).toBe('未知')
    expect(formatPower('0')).toBe('0 W')
    expect(formatFieldValue('txPwr', '2.5')).toBe('2.5 W')
    expect(formatFieldValue('rig', 'H')).toBe('H')
  })
  it.each(['-1', '1e2', 'unknown', '1 W', 'HH', 'H5', 'X'])('拒绝非标准功率 %s', (value) => {
    expect(qsoFormErrors({ ...valid(), txPwr: value })).toContain(
      '我方发射功率请填写非负瓦数或选择 H、M、L 档，未知请留空。',
    )
    expect(qsoFormErrors({ ...valid(), rxPwr: value })).toContain(
      '对方发射功率请填写非负瓦数或选择 H、M、L 档，未知请留空。',
    )
  })
})

describe('缺项编辑确认资料', () => {
  it('不区分来源：缺项单独列出，编辑合法性只拒绝已填非法值', () => {
    const input = emptyQso('')
    expect(qsoMissingFields(input)).toHaveLength(8)
    expect(qsoFormErrors(input, true)).toEqual([])
    expect(qsoFormErrors(input)).toEqual(qsoMissingFields(input))
    expect(qsoFormErrors({ ...input, freq: '-1' }, true)).toContain(
      '频率应为大于 0 的十进制数，单位 MHz。',
    )
    expect(qsoMissingFields(valid())).toEqual([])
  })
  it('位置互补包含国际字段，空白仍列为缺项', () => {
    const input = {
      ...valid(),
      myCity: ' ',
      address: '',
      details: { myCityIntl: '北京', addressIntl: '上海' },
    }
    expect(qsoMissingFields(input)).toEqual([])
    expect(qsoMissingFields({ ...input, details: {} })).toHaveLength(2)
  })
  it('重新读取后不携带上次缺项确认', () => {
    const input = { ...valid(), confirmIncomplete: true }
    expect(qsoToForm(input)).not.toHaveProperty('confirmIncomplete')
  })
})
