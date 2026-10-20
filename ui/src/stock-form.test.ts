import { expect, it } from 'vitest'
import { stockQuantity } from './stock-form'

it('库存录入保留零及安全整数上界，不把超界整数舍入提交', () => {
  expect(stockQuantity('0')).toBe(0)
  expect(stockQuantity(' 00120 ')).toBe(120)
  expect(stockQuantity('9007199254740991')).toBe(Number.MAX_SAFE_INTEGER)
  expect(stockQuantity('9007199254740992')).toBeNull()
  expect(stockQuantity('9007199254740993')).toBeNull()
})

it('数量缺省、负数、小数、指数和非法字符不转换成可提交的数量', () => {
  for (const text of ['', ' ', '-1', '1.5', '1e3', 'Infinity', 'NaN', '１２']) {
    expect(stockQuantity(text)).toBeNull()
  }
})
