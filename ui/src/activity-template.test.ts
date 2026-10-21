import { describe, expect, it } from 'vitest'
import { activityTemplatePlan, applyActivityTemplate } from './activity-template'
import { emptyQso } from './qso-form'
import type { StationTemplate } from './activity-api'

const template = (values: Partial<StationTemplate> = {}): StationTemplate => ({
  myRig: null,
  myAntenna: null,
  myFeedline: null,
  txPwr: null,
  myCity: null,
  myGridsquare: null,
  ...values,
})

describe('新QSO选择活动与台站模板', () => {
  it('首轮从空表单合成我方完整呼号，填入已知模板而不造成主呼号假冲突', () => {
    const input = emptyQso('')
    const plan = activityTemplatePlan(input, 'BI1KBU', {
      callsignSuffix: 'P',
      template: template({ myRig: 'IC-705', txPwr: '0', myCity: '北京' }),
    })
    expect(plan.differences).toEqual([])
    expect(applyActivityTemplate(plan, false)).toMatchObject({
      stationCallsign: 'BI1KBU/P',
      myRig: 'IC-705',
      txPwr: '0',
      myCity: '北京',
    })
    expect(input.stationCallsign).toBe('')
  })

  it('自动填空；取消覆盖保留不同的已有实际值和对方资料', () => {
    const input = {
      ...emptyQso('BI1KBU/M'),
      myRig: '旧设备',
      myCity: '上海',
      call: 'BA1ABC',
      rig: '对方设备',
    }
    const plan = activityTemplatePlan(input, 'BI1KBU', {
      callsignSuffix: 'P',
      template: template({ myRig: '新设备', myCity: '北京', myAntenna: 'DP' }),
    })
    expect(plan.differences.map((item) => item.field)).toEqual([
      'stationCallsign',
      'myRig',
      'myCity',
    ])
    expect(applyActivityTemplate(plan, false)).toMatchObject({
      stationCallsign: 'BI1KBU/M',
      myRig: '旧设备',
      myCity: '上海',
      myAntenna: 'DP',
      call: 'BA1ABC',
      rig: '对方设备',
    })
    expect(input.myAntenna).toBe('')
  })

  it('明确确认后覆盖存在差异的模板字段，相同值不重复列为冲突', () => {
    const input = { ...emptyQso('BI1KBU/P'), myRig: '旧设备', myCity: '北京' }
    const plan = activityTemplatePlan(input, 'BI1KBU', {
      callsignSuffix: 'P',
      template: template({ myRig: '新设备', myCity: '北京' }),
    })
    expect(plan.differences.map((item) => item.field)).toEqual(['myRig'])
    expect(applyActivityTemplate(plan, true)).toMatchObject({
      stationCallsign: 'BI1KBU/P',
      myRig: '新设备',
      myCity: '北京',
    })
  })

  it('空模板和历史null模板不清空任何已有资料，空白模板字段也不覆盖', () => {
    const input = { ...emptyQso('BI1KBU'), myRig: '实际设备', myCity: '北京' }
    for (const value of [null, template(), template({ myRig: '  ' })]) {
      const plan = activityTemplatePlan(input, 'BI1KBU', { callsignSuffix: null, template: value })
      expect(plan.differences).toEqual([])
      expect(applyActivityTemplate(plan, true)).toEqual(input)
    }
  })

  it('常用、自填及多段后缀均按原后缀组合，后续连续录入仍可使用同一活动', () => {
    for (const suffix of ['P', 'M', 'MM', 'AM', 'QRP', 'PORTABLE', 'P/QRP']) {
      const activity = { callsignSuffix: suffix, template: template({ myGridsquare: 'OM89' }) }
      const next = applyActivityTemplate(
        activityTemplatePlan(emptyQso(''), 'BI1KBU', activity),
        false,
      )
      expect(next.stationCallsign).toBe(`BI1KBU/${suffix}`)
      expect(next.myGridsquare).toBe('OM89')
    }
  })

  it('服务端标准化后的斜杠后缀不会再次添加斜杠', () => {
    const plan = activityTemplatePlan(emptyQso(''), 'BI1KBU', {
      callsignSuffix: '/P/QRP',
      template: null,
    })
    expect(applyActivityTemplate(plan, false).stationCallsign).toBe('BI1KBU/P/QRP')
  })
})
