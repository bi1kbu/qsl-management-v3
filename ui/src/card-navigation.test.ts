import { expect, it } from 'vitest'
import { cardFiltersFromQuery, cardFiltersQuery, cardListQuery } from './card-navigation'

it('从详情及编辑返回列表保留软删或待补筛选与页码，不带入其他对象参数', () => {
  expect(cardListQuery({ page: '3', deleted: 'true', cardId: 'old', callsignId: 'other' })).toEqual(
    { page: '3', deleted: 'true' },
  )
  expect(cardListQuery({ page: '2', pending: 'true' })).toEqual({ page: '2', pending: 'true' })
  expect(cardListQuery({ deleted: 'true', pending: 'true' })).toEqual({
    page: undefined,
    deleted: 'true',
  })
})

it('筛选往返详情保留全部条件与未释放 false，丢弃无效状态', () => {
  const input = {
    page: '4',
    callsignId: 'A',
    cardDesignId: 'design-1',
    batchId: 'batch-2',
    stage: 'REWORK',
    released: 'false',
    delivery: 'RETURN_PENDING',
  }
  expect(cardListQuery(input)).toEqual({
    page: '4',
    cardDesignId: 'design-1',
    batchId: 'batch-2',
    stage: 'REWORK',
    released: 'false',
    delivery: 'RETURN_PENDING',
  })
  expect(cardFiltersFromQuery({ stage: 'other', released: '0', delivery: 'unknown' })).toEqual({})
  expect(cardFiltersQuery({ released: false })).toEqual({ released: 'false' })
})
