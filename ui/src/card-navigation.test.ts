import { expect, it } from 'vitest'
import { cardListQuery } from './card-navigation'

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
