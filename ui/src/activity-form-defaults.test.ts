import { describe, expect, it } from 'vitest'
import type { Activity } from './activity-api'
import { activityDefaultChanges } from './activity-form-defaults'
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
})
