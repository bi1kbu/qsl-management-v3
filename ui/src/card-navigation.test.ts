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
    keyword: 'ABC',
    cardDesignId: 'design-1',
    stage: 'MADE',
    released: 'false',
    delivery: 'OPERATION_PENDING',
  }
  expect(cardListQuery(input)).toEqual({
    keyword: 'ABC',
    page: '4',
    cardDesignId: 'design-1',
    stage: 'MADE',
    released: 'false',
    delivery: 'OPERATION_PENDING',
  })
  expect(cardFiltersFromQuery({ stage: 'other', released: '0', delivery: 'unknown' })).toEqual({})
  expect(cardFiltersQuery({ released: false })).toEqual({ released: 'false' })
})

it('眼球类型与历史登记归属往返保留，未知类型不会送入查询', () => {
  expect(
    cardListQuery({ page: '2', type: 'EYEBALL_ONLINE', exchangeId: 'exchange-1', deleted: 'true' }),
  ).toEqual({ page: '2', type: 'EYEBALL_ONLINE', exchangeId: 'exchange-1', deleted: 'true' })
  expect(cardFiltersFromQuery({ type: 'invalid' })).toEqual({})
  expect(cardFiltersQuery({ type: 'QSL' })).toEqual({ type: 'QSL' })
})

it('线下面交的类型与三种交付筛选往返保留', () => {
  for (const delivery of ['OFFLINE_PENDING', 'OFFLINE_UNKNOWN', 'HANDED_OVER']) {
    expect(cardListQuery({ type: 'EYEBALL_OFFLINE', delivery, exchangeId: 'offline-1' })).toEqual({
      page: undefined,
      type: 'EYEBALL_OFFLINE',
      delivery,
      exchangeId: 'offline-1',
    })
  }
})

it('卡片列表不再接受或保留库存批次筛选', () => {
  expect(cardListQuery({ cardDesignId: 'design-1', batchId: 'removed-batch' })).toEqual({
    cardDesignId: 'design-1',
    page: undefined,
  })
})
