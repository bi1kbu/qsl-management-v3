import { expect, it } from 'vitest'
import {
  qsoFiltersFromQuery,
  qsoPageFromQuery,
  qsoRangeError,
  qsoRequest,
  qsoRouteQuery,
} from './qso-query'

it('保留URL中的完整筛选及已删视图，并忽略重复或非法查询值', () => {
  expect(
    qsoFiltersFromQuery({
      qsoFrom: '2026-01-01',
      qsoTo: ['2026-01-02', '2026-01-03'],
      qsoActivityId: 'activity-1',
      qsoBand: '20m',
      qsoMode: 'FT8',
      qsoCall: ' JA1ABC/P ',
      qsoKeyword: ' Ja1 ',
      qsoTag: ' 台网 ',
      qsoDeleted: 'true',
    }),
  ).toEqual({
    from: '2026-01-01',
    to: '',
    activityId: 'activity-1',
    band: '20m',
    mode: 'FT8',
    call: ' JA1ABC/P ',
    keyword: ' Ja1 ',
    tag: ' 台网 ',
    deleted: true,
  })
  expect(qsoPageFromQuery({ page: '-1' })).toBe(1)
})

it('UTC日期可任意跨度且首尾包含，拒绝无效日期和倒序', () => {
  expect(qsoRangeError({ from: '2024-02-29', to: '2026-10-22' })).toBe('')
  expect(qsoRangeError({ from: '2025-02-29', to: '' })).not.toBe('')
  expect(qsoRangeError({ from: '2026-10-23', to: '2026-10-22' })).not.toBe('')
  expect(qsoRangeError({ from: '', to: '2026-10-22' })).toBe('')
})

it('请求仅发送已填写筛选，URL往返保留分页、固定实例与其他查询上下文', () => {
  const filters = qsoFiltersFromQuery({
    qsoFrom: '2026-01-01',
    qsoCall: ' JA1ABC/P ',
    qsoKeyword: ' Ja1 ',
    qsoTag: ' 会员 ',
  })
  expect(qsoRequest(filters, 2)).toEqual({
    from: '2026-01-01',
    to: undefined,
    activityId: undefined,
    band: undefined,
    mode: undefined,
    call: 'JA1ABC/P',
    keyword: 'Ja1',
    tag: '会员',
    page: 2,
    size: 20,
  })
  expect(qsoRouteQuery({ callsignId: 'old', tab: 'facts' }, filters, 2, 'fixed')).toMatchObject({
    callsignId: 'fixed',
    page: '2',
    tab: 'facts',
    qsoFrom: '2026-01-01',
    qsoCall: ' JA1ABC/P ',
    qsoKeyword: ' Ja1 ',
    qsoTag: '会员',
  })
})

it('旧链接和清空的关键词不限制查询', () => {
  for (const value of [undefined, '  ', ['first', 'again']]) {
    expect(qsoRequest(qsoFiltersFromQuery({ qsoKeyword: value }), 1).keyword).toBeUndefined()
    expect(qsoRequest(qsoFiltersFromQuery({ qsoTag: value }), 1).tag).toBeUndefined()
  }
})
