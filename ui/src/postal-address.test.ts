import { expect, it } from 'vitest'
import { postalAddressIssue, postalPasteIssue } from './postal-address'

it.each(['\n', '\r\n', '\r', '\v', '\f', '\u0085', '\u2028', '\u2029'])(
  '单行邮寄字段粘贴含内部换行 %j 时提示分栏，带入的多行原文仍须手工整理',
  (separator) => {
    const text = '北京市海淀区' + separator + '示例路  12 号'
    expect(postalPasteIssue(text)).toContain('分栏粘贴')
    expect(postalAddressIssue({ addressLine1: null, addressLine2: text })).toContain('换行')
  },
)

it.each(['', '  ', '中国', '海淀区, 北京', 'Room  502, 12 Test Road', '\n 一行地址 \r\n'])(
  '允许单行邮寄资料和外围空白 %j',
  (text) => {
    expect(postalPasteIssue(text)).toBeUndefined()
  },
)
