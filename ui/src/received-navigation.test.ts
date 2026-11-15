import { expect, it } from 'vitest'
import {
  receivedListQuery,
  receivedFiltersFromQuery,
  receivedFiltersQuery,
  receivedFilterError,
} from './received-navigation'
it('详情往返只保留实物列表页码及隐藏模式，不串入别的实例对象参数', () => {
  expect(
    receivedListQuery({ page: '3', deleted: 'true', cardId: 'foreign', callsignId: 'foreign' }),
  ).toEqual({ page: '3', deleted: 'true' })
  expect(receivedListQuery({ page: '2', deleted: 'false' })).toEqual({ page: '2' })
})

it('关键词、类型、编号、呼号和UTC日期范围往返详情保留，支持无上限跨度与单边范围', () => {
  const query = {
    page: '4',
    deleted: 'true',
    keyword: 'JA1',
    kind: 'OTHER',
    number: 'R-000012',
    call: 'JA1ABC/P',
    from: '1900-01-01',
    to: '2099-12-31',
  }
  expect(receivedListQuery(query)).toEqual(query)
  expect(receivedFilterError(receivedFiltersFromQuery(query))).toBe('')
  expect(receivedFilterError({ from: '2026-01-01' })).toBe('')
  expect(receivedFilterError({ to: '2026-12-31' })).toBe('')
  expect(receivedFiltersQuery({ kind: 'EYEBALL', call: 'JA1ABC' })).toEqual({
    kind: 'EYEBALL',
    call: 'JA1ABC',
  })
})
it('非法或倒置日期明确阻断查询，不补造另一边日期', () => {
  expect(receivedFilterError({ from: '2026-02-29' })).not.toBe('')
  expect(receivedFilterError({ to: '0000-01-01' })).not.toBe('')
  expect(receivedFilterError({ from: '2026-02-01', to: '2026-01-31' })).not.toBe('')
  expect(
    receivedFiltersFromQuery({
      keyword: '  ',
      kind: 'bad',
      number: ['a', 'b'],
      call: ' JA1ABC ',
      from: '2026-01-01',
    }),
  ).toEqual({ call: 'JA1ABC', from: '2026-01-01' })
  expect(receivedFiltersFromQuery({ keyword: ' R-01 ' })).toEqual({ keyword: 'R-01' })
})
