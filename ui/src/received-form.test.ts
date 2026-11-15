import { expect, it } from 'vitest'
import {
  emptyReceivedForm,
  receivedSourceText,
  receivedFormErrors,
  receivedCreateMustKeepOriginal,
  receivedFields,
  receivedToForm,
  canReadDeletedReceived,
} from './received-form'

it('QSL和眼球卡要求对方完整呼号，其他纪念物允许呼号未知且名称选填', () => {
  const form = { ...emptyReceivedForm(), receivedDate: '2026-10-27' }
  expect(receivedFormErrors(form)).toEqual(['请填写对方完整呼号。'])
  expect(receivedFormErrors({ ...form, kind: 'EYEBALL' })).toEqual(['请填写对方完整呼号。'])
  expect(receivedFormErrors({ ...form, kind: 'OTHER' })).toEqual([])
  expect(receivedFormErrors({ ...form, call: 'JA1ABC/P' })).toEqual([])
})
it('只接受真实收到日期，不把缺项补成今天或接受伪造时间', () => {
  const form = { ...emptyReceivedForm(), kind: 'OTHER' as const }
  for (const receivedDate of [
    '',
    '2026-02-29',
    '2026-04-31',
    '0000-01-01',
    '2026-10-27T00:00:00Z',
    '2026/10/27',
  ]) {
    expect(receivedFormErrors({ ...form, receivedDate })).toHaveLength(1)
  }
  for (const receivedDate of ['2028-02-29', '2026-01-01', '2026-12-31']) {
    expect(receivedFormErrors({ ...form, receivedDate })).toEqual([])
  }
})
it('校验保留用户填写的日期和中文原文，不生成收到时间', () => {
  const form = {
    ...emptyReceivedForm(),
    kind: 'OTHER' as const,
    receivedDate: '2026-01-01',
    name: '纪念章',
    note: ' 原样保留\n中文说明 ',
  }
  const before = JSON.stringify(form)
  expect(receivedFormErrors(form)).toEqual([])
  expect(JSON.stringify(form)).toBe(before)
  expect(form).not.toHaveProperty('receivedTime')
})

it('非纪念物不能静默提交隐藏名称，转换只将可选空值映射null并保留原日期', () => {
  const form = {
    ...emptyReceivedForm(),
    call: 'JA1ABC',
    receivedDate: '2026-10-27',
    name: '待清理名称',
  }
  expect(receivedFormErrors(form)).toEqual(['只有其他纪念物可以填写具体名称。'])
  const fields = receivedFields({ ...form, name: '' })
  expect(fields).toEqual({
    kind: 'QSL',
    call: 'JA1ABC',
    receivedDate: '2026-10-27',
    name: null,
    note: null,
    source: null,
  })
  expect(receivedToForm(fields)).toEqual({ ...form, name: '' })
})
it('创建未知结果后持续冻结原请求，后次403/400不能否定前次可能写入', () => {
  for (const status of [undefined, 409, 500, 503])
    expect(receivedCreateMustKeepOriginal(false, status)).toBe(true)
  for (const status of [400, 401, 403])
    expect(receivedCreateMustKeepOriginal(false, status)).toBe(false)
  for (const status of [400, 401, 403, 409, 503, undefined])
    expect(receivedCreateMustKeepOriginal(true, status)).toBe(true)
})
it('隐藏记录入口只给管理者，封锁时沿用可审计的只读核查边界', () => {
  const permissions = { p03Manage: false, readAudit: false }
  expect(canReadDeletedReceived({ blocked: false, permissions })).toBe(false)
  expect(
    canReadDeletedReceived({ blocked: false, permissions: { ...permissions, p03Manage: true } }),
  ).toBe(true)
  expect(
    canReadDeletedReceived({ blocked: false, permissions: { ...permissions, readAudit: true } }),
  ).toBe(false)
  expect(
    canReadDeletedReceived({ blocked: true, permissions: { ...permissions, readAudit: true } }),
  ).toBe(true)
})

it('来源场景独立保存，历史未知日期不补造，活动和关联说明仍为原备注', () => {
  const fields = {
    kind: 'EYEBALL' as const,
    call: 'BG0TST',
    receivedDate: null,
    name: null,
    note: '线下活动：交流会\n原关联说明：人工核对',
    source: 'OFFLINE_EYEBALL' as const,
  }
  const form = receivedToForm(fields)
  expect(form.receivedDate).toBe('')
  expect(form.source).toBe('OFFLINE_EYEBALL')
  expect(receivedSourceText(form.source)).toBe('线下眼球')
  expect(receivedSourceText(null)).toBe('未记录')
  expect(receivedFields(form).note).toBe(fields.note)
  expect(receivedFields(form).source).toBe(fields.source)
})
