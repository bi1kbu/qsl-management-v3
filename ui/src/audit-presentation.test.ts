import { expect, it } from 'vitest'
import {
  auditActionText,
  auditFieldText,
  auditResourceText,
  auditValueText,
} from './audit-presentation'

it('审计前后值保留null、空字符串、中文和格式化原文的区别', () => {
  expect(auditValueText(null)).toBe('无值（null）')
  expect(auditValueText('')).toBe('空字符串')
  expect(auditValueText('北京\n原始资料')).toBe('北京\n原始资料')
})

it('已知资源保留原名供准确筛选，未知资源原样显示', () => {
  expect(auditResourceText('Qso')).toBe('通联（Qso）')
  expect(auditResourceText('NewResource')).toBe('NewResource')
})

it.each([
  ['usages.qsl', 'QSL'],
  ['usages.eyeballOnline', '线上眼球'],
  ['usages.eyeballOffline', '线下眼球'],
])('卡款可用类型字段 %s 显示明确类型及原字段名', (field, label) => {
  expect(auditFieldText('CardDesign', field)).toBe(`${label}可用（${field}）`)
})

it('其他审计字段保持原名，不将图片用途当成卡款可用类型', () => {
  expect(auditFieldText('CardDesign', 'unknown')).toBe('unknown')
  expect(auditFieldText('ReceivedItem', 'purpose')).toBe('purpose')
  expect(auditFieldText('ReceivedItem', 'usages.qsl')).toBe('usages.qsl')
})

it('眼球登记审计使用可读资源及动作，未知动作保留原码', () => {
  expect(auditResourceText('EyeballExchange')).toBe('眼球登记（EyeballExchange）')
  expect(auditActionText('EyeballExchange', 'READ_CONTENT')).toBe('读取登记内容（READ_CONTENT）')
  expect(auditActionText('EyeballExchange', 'UNKNOWN')).toBe('UNKNOWN')
})

it('逐卡面交审计显示真实动作码并附可读说明', () => {
  expect(auditActionText('Card', 'RECORD_HANDOVER')).toBe('记录或核实面交（RECORD_HANDOVER）')
})

it('收到实物的重要读写审计有独立可读标签', () => {
  expect(auditResourceText('ReceivedItem')).toBe('收到实物（ReceivedItem）')
  expect(auditActionText('ReceivedItem', 'SOFT_DELETE')).toBe('软删除实物（SOFT_DELETE）')
})
