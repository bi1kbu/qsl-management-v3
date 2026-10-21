import { expect, it } from 'vitest'
import { auditResourceText, auditValueText } from './audit-presentation'

it('审计前后值保留null、空字符串、中文和格式化原文的区别', () => {
  expect(auditValueText(null)).toBe('无值（null）')
  expect(auditValueText('')).toBe('空字符串')
  expect(auditValueText('北京\n原始资料')).toBe('北京\n原始资料')
})

it('已知资源保留原名供准确筛选，未知资源原样显示', () => {
  expect(auditResourceText('Qso')).toBe('通联（Qso）')
  expect(auditResourceText('NewResource')).toBe('NewResource')
})
