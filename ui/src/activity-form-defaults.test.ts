import { describe, expect, it } from 'vitest'
import type { Activity, ContestPresetField } from './activity-api'
import {
  activityDefaultChanges,
  contestDefaultChanges,
  regularPresetDefaultChanges,
} from './activity-form-defaults'
import {
  contestInputHint,
  entryFieldValue,
  isMappedEntryField,
  writeEntryField,
} from './contest-entry-fields'
import { emptyQso } from './qso-form'

const activity: Pick<Activity, 'callsignSuffix' | 'defaults'> = {
  callsignSuffix: 'P',
  defaults: {
    rigs: 'IC-705',
    antennas: null,
    feedlines: 'RG-58',
    powers: '10',
    cities: '北京',
    gridsquares: 'OM89',
  },
}

describe('活动默认资料套用', () => {
  it('初次及保存后空表单带入完整呼号和有效默认，不补日期时间或对方资料', () => {
    for (let entry = 0; entry < 2; entry++) {
      const form = emptyQso('')
      const plan = activityDefaultChanges(form, 'BI1ABC', activity)
      expect(plan.conflicts).toEqual([])
      for (const change of plan.empty) form[change.field] = change.after
      expect(form).toMatchObject({
        stationCallsign: 'BI1ABC/P',
        myRig: 'IC-705',
        myFeedline: 'RG-58',
        txPwr: '10',
        myCity: '北京',
        myGridsquare: 'OM89',
        myAntenna: '',
        call: '',
        qsoDate: '',
        timeOn: '',
        freq: '',
        band: '',
      })
    }
  })

  it('切换时区分填空和覆盖，比较不修改原表单，拒绝覆盖仍保留实际值', () => {
    const form = { ...emptyQso('BI1ABC/M'), myCity: '天津', myRig: 'IC-705' }
    const before = structuredClone(form)
    const plan = activityDefaultChanges(form, 'BI1ABC', activity)
    expect(form).toEqual(before)
    expect(plan.conflicts.map(({ field }) => field)).toEqual(['stationCallsign', 'myCity'])
    for (const change of plan.empty) form[change.field] = change.after
    expect(form.stationCallsign).toBe('BI1ABC/M')
    expect(form.myCity).toBe('天津')
    expect(form.myGridsquare).toBe('OM89')
    for (const change of plan.conflicts) form[change.field] = change.after
    expect(form.stationCallsign).toBe('BI1ABC/P')
    expect(form.myCity).toBe('北京')
  })

  it('未设默认不清除已填资料，不改变扩展字段与对方资料', () => {
    const form = {
      ...emptyQso('BI1ABC/P'),
      myAntenna: '手选天线',
      call: 'BG1XYZ',
      details: { myCityIntl: '原国际地点' },
    }
    const plan = activityDefaultChanges(form, 'BI1ABC', activity)
    expect([...plan.empty, ...plan.conflicts].some(({ field }) => field === 'myAntenna')).toBe(
      false,
    )
    expect(form.details.myCityIntl).toBe('原国际地点')
    expect(form.call).toBe('BG1XYZ')
  })

  it('常规只带入模式默认，旧对方呼号和频率不补空也不覆盖草稿', () => {
    const form = { ...emptyQso('BI1ABC/P'), mode: 'FT8' }
    const plan = activityDefaultChanges(form, 'BI1ABC', {
      ...activity,
      regularDefaults: { call: 'BA1ABC', mode: 'CW', freq: '14.060' },
    })
    expect(plan.conflicts).toEqual([{ field: 'mode', label: '模式', before: 'FT8', after: 'CW' }])
    expect([...plan.empty, ...plan.conflicts].map(({ field }) => field)).not.toContain('call')
    expect([...plan.empty, ...plan.conflicts].map(({ field }) => field)).not.toContain('freq')
    expect(form.mode).toBe('FT8')
  })

  it('竞赛默认值格式转换并保留扩展字段，已知活动候选只用于预设包含的字段', () => {
    const form = emptyQso('')
    const details = { CUSTOM_EXCHANGE: '99' }
    const plan = contestDefaultChanges(form, details, 'BI1ABC', activity, [
      { name: '日期', adifKey: 'QSO_DATE', type: 'TEXT', required: true, defaultValue: '20261127' },
      { name: '时间', adifKey: 'TIME_ON', type: 'TEXT', required: true, defaultValue: '055203' },
      { name: '呼号', adifKey: 'CALL', type: 'TEXT', required: true, defaultValue: 'BA1ABC' },
      { name: '频率', adifKey: 'FREQ', type: 'NUMBER', required: true, defaultValue: '14.06' },
      { name: '设备', adifKey: 'MY_RIG', type: 'TEXT', required: false },
      {
        name: '交换编号',
        adifKey: 'CUSTOM_EXCHANGE',
        type: 'INTEGER',
        required: true,
        defaultValue: '100',
      },
    ])
    expect(plan.empty.map(({ field, after }) => [field, after])).toEqual([
      ['stationCallsign', 'BI1ABC/P'],
      ['qsoDate', '2026-11-27'],
      ['timeOn', '05:52:03'],
      ['MY_RIG', 'IC-705'],
    ])
    expect(plan.conflicts).toEqual([
      {
        field: 'CUSTOM_EXCHANGE',
        label: '交换编号',
        contestDetail: true,
        before: '99',
        after: '100',
      },
    ])
    expect(details).toEqual({ CUSTOM_EXCHANGE: '99' })
  })

  it('常规预设默认值优先，频率和波段的旧默认均不带入录入', () => {
    const form = { ...emptyQso('BI1ABC/P'), myRig: '当前设备' }
    const plan = regularPresetDefaultChanges(
      form,
      { MY_RIG: form.myRig },
      'BI1ABC',
      { ...activity, regularDefaults: { freq: '14.250', band: '20m' } },
      [
        {
          name: '设备',
          adifKey: 'MY_RIG',
          type: 'TEXT',
          required: false,
          defaultValue: '配置设备',
        },
      ],
    )
    expect(
      [...plan.empty, ...plan.conflicts].some(({ field }) => field === 'freq' || field === 'band'),
    ).toBe(false)
    expect(plan.conflicts).toEqual([
      {
        field: 'MY_RIG',
        label: '设备',
        before: '当前设备',
        after: '配置设备',
        contestDetail: true,
      },
    ])
  })
})

it('十进制字段只展示预设的取值范围', () => {
  const field: ContestPresetField = {
    name: '发射功率',
    adifKey: 'TX_PWR',
    type: 'NUMBER',
    required: false,
  }
  expect(contestInputHint(field)).toBeUndefined()
  expect(contestInputHint({ ...field, min: '0', max: '100' })).toBe('最小 0 · 最大 100')
  expect(contestInputHint({ ...field, type: 'INTEGER' })).toBe('整数')
})

describe('活动预设和完整录入共用草稿', () => {
  it('标准模式 修改的通联资料在完整模式可编辑，自定义值保持独立', () => {
    const form = emptyQso('BI1ABC')
    const extras = {}
    writeEntryField(form, extras, 'MY_RIG', 'FT-891')
    writeEntryField(form, extras, 'TIME_OFF', '102056')
    writeEntryField(form, extras, 'CUSTOM_SERIAL', '0010')
    expect(form.myRig).toBe('FT-891')
    expect(form.details?.timeOff).toBe('10:20:56')
    expect(extras).toEqual({ CUSTOM_SERIAL: '0010' })
    form.myRig = 'IC-7300'
    expect(entryFieldValue(form, extras, 'MY_RIG')).toBe('IC-7300')
    expect(entryFieldValue(form, extras, 'TIME_OFF')).toBe('102056')
    expect(entryFieldValue(form, extras, 'CUSTOM_SERIAL')).toBe('0010')
    expect(isMappedEntryField('MY_RIG')).toBe(true)
    expect(isMappedEntryField('CUSTOM_SERIAL')).toBe(false)
  })
})
