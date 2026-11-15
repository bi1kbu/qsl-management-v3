import { expect, it } from 'vitest'
import { parcelFilters, parcelListQuery } from './parcel-navigation'
it('实例查询不发送站点sender筛选，false与部分确认不是缺省值', () => {
  const query = {
    keyword: 'a1',
    callsignId: 'a',
    senderId: 'b',
    dispatched: 'false',
    received: 'PARTIAL',
    recipientCallsign: 'BA1ABC',
    route: 'BUREAU',
    from: '2026-10-01',
    to: '2026-10-28',
    page: '3',
    pending: 'true',
    unexpected: 'x',
  }
  expect(parcelFilters(query)).toEqual({
    keyword: 'a1',
    dispatched: false,
    received: 'PARTIAL',
    recipientCallsign: 'BA1ABC',
    route: 'BUREAU',
    from: '2026-10-01',
    to: '2026-10-28',
  })
  expect(parcelFilters(query, true).senderId).toBe('b')
  expect(parcelListQuery(query, 'a')).toEqual({
    keyword: 'a1',
    callsignId: 'a',
    senderId: 'b',
    dispatched: 'false',
    received: 'PARTIAL',
    recipientCallsign: 'BA1ABC',
    route: 'BUREAU',
    from: '2026-10-01',
    to: '2026-10-28',
    page: '3',
    pending: 'true',
  })
})
