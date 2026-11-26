import { expect, it } from 'vitest'
import { pageSelection, sortRowsBy } from './table-order'

it('当页全选去重，取消当页选择保留其他页', () => {
  const selected = pageSelection(['other', 'visible-2'], ['visible-1', 'visible-2'], true)
  expect(selected).toEqual(['other', 'visible-2', 'visible-1'])
  expect(pageSelection(selected, ['visible-1', 'visible-2'], false)).toEqual(['other'])
})

it('本地表格排序保留相同键的原次序，两个方向都将未记录项放在最后', () => {
  const rows = [
    { id: 'unknown', value: null },
    { id: 'ten', value: 10 },
    { id: 'two-a', value: 2 },
    { id: 'two-b', value: 2 },
  ]
  expect(sortRowsBy(rows, (row) => row.value, 'ASC').map((row) => row.id)).toEqual([
    'two-a',
    'two-b',
    'ten',
    'unknown',
  ])
  expect(sortRowsBy(rows, (row) => row.value, 'DESC').map((row) => row.id)).toEqual([
    'ten',
    'two-a',
    'two-b',
    'unknown',
  ])
  expect(rows[0]?.id).toBe('unknown')
})
