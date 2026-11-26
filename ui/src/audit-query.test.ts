import { expect, it } from 'vitest'
import {
  auditFiltersFromQuery,
  auditPageFromQuery,
  auditRangeError,
  auditObjectPanelKey,
  auditRequest,
  auditRouteQuery,
  recentAuditDays,
  auditSearchError,
  auditViewRequest,
  auditContextRouteKey,
} from './audit-query'

it('最近7天与30天以UTC今日为末日且包含首尾，不采用本地日期', () => {
  const now = new Date('2026-01-01T00:30:00Z')
  expect(recentAuditDays(7, now)).toEqual({ from: '2025-12-26', to: '2026-01-01' })
  expect(recentAuditDays(30, now)).toEqual({ from: '2025-12-03', to: '2026-01-01' })
})

it('允许不限跨度的合法日期，拒绝溢出、非闰日、错误格式及倒序', () => {
  expect(auditRangeError({ from: '2024-02-29', to: '2026-10-21' })).toBe('')
  for (const from of ['2025-02-29', '2026-02-30', '2026-13-01', '2026-1-01', '0000-01-01'])
    expect(auditRangeError({ from, to: '2026-12-31' })).not.toBe('')
  expect(auditRangeError({ from: '2026-10-22', to: '2026-10-21' })).not.toBe('')
})

it('显式非法URL日期不退回默认查询，缺省才使用最近7天', () => {
  expect(auditFiltersFromQuery({}, new Date('2026-10-21T00:00:00Z')).from).toBe('2026-10-15')
  expect(auditFiltersFromQuery({ auditFrom: ['2026-10-01', '2026-10-02'] }).from).toBe('')
  expect(auditRangeError(auditFiltersFromQuery({ auditFrom: '' }))).not.toBe('')
  expect(auditPageFromQuery({ auditPage: '-1' })).toBe(1)
})

it('固定实例与对象不能被URL筛选扩围，保留其他业务分页和查询参数', () => {
  const filters = auditFiltersFromQuery({
    auditCallsignId: 'other',
    auditResource: 'Parcel',
    auditObjectId: 'other-object',
    auditActor: 'operator',
    auditKeyword: ' check-me ',
  })
  const scope = { callsignId: 'mine', object: { resource: 'Qso', objectId: 'qso-1' } }
  const request = auditRequest(filters, 3, scope)
  expect(request).not.toHaveProperty('callsignId')
  expect(request).toMatchObject({
    resource: 'Qso',
    objectId: 'qso-1',
    actor: 'operator',
    keyword: 'check-me',
    page: 3,
  })
  expect(
    auditRouteQuery({ page: '8', callsignId: 'mine', pending: 'true' }, filters, 2, scope),
  ).toMatchObject({
    page: '8',
    callsignId: 'mine',
    pending: 'true',
    auditPage: '2',
    auditCallsignId: undefined,
    auditResource: undefined,
    auditObjectId: undefined,
  })
})

it('全站筛选才发送callsignId，实例路径不重复发送范围参数', () => {
  const filters = auditFiltersFromQuery({ auditCallsignId: 'selected' })
  expect(auditRequest(filters, 1, {})).toHaveProperty('callsignId', 'selected')
  expect(auditRequest(filters, 1, { callsignId: 'fixed' })).not.toHaveProperty('callsignId')
})

it('对象面板展开标识在筛选分页导航后保留，不能打开其他实例或对象', () => {
  const object = { resource: 'Qso', objectId: 'qso-1' }
  const key = auditObjectPanelKey('instance-1', object)
  const query = { callsignId: 'instance-1', auditOpen: key, auditPage: '1' }
  const next = auditRouteQuery(query, auditFiltersFromQuery(query), 2, {
    callsignId: 'instance-1',
    object,
  })
  expect(next.auditOpen).toBe(key)
  expect(next.auditPage).toBe('2')
  expect(key).not.toBe(auditObjectPanelKey('instance-2', object))
  expect(key).not.toBe(auditObjectPanelKey('instance-1', { resource: 'Card', objectId: 'qso-1' }))
  expect(key).not.toBe(auditObjectPanelKey('instance-1', { resource: 'Qso', objectId: 'qso-2' }))
})

it('摘要固定对象与可编辑筛选分开，非法排序和过长筛选不能绕过服务端改成本地查询', () => {
  const filters = auditFiltersFromQuery({ auditOrder: 'ASC', auditResource: 'Card' })
  expect(
    auditViewRequest(filters, 1, { object: { resource: 'Qso', objectId: 'q-1' } }),
  ).toMatchObject({ order: 'ASC', resource: 'Qso', fixedResource: 'Qso', fixedObjectId: 'q-1' })
  expect(auditSearchError(filters)).toBe('')
  expect(auditSearchError({ ...filters, order: 'bad' })).not.toBe('')
  expect(auditSearchError({ ...filters, actor: 'a'.repeat(254) })).not.toBe('')
  expect(auditSearchError({ ...filters, keyword: 'a'.repeat(254) })).not.toBe('')
})

it('只忽略审计导航；业务分页、实例、详情路径及未知参数仍触发宿主上下文重新加载', () => {
  const route = { path: '/records/q-1', hash: '', query: { callsignId: 'a', page: '2' } }
  const key = auditContextRouteKey(route)
  expect(
    auditContextRouteKey({
      ...route,
      query: {
        ...route.query,
        auditPage: '3',
        auditActor: 'alice',
        auditKeyword: 'test',
        auditOrder: 'ASC',
        auditOpen: 'object',
      },
    }),
  ).toBe(key)
  for (const query of [
    { ...route.query, callsignId: 'b' },
    { ...route.query, page: '3' },
    { ...route.query, auditUnknown: 'x' },
  ])
    expect(auditContextRouteKey({ ...route, query })).not.toBe(key)
  expect(auditContextRouteKey({ ...route, path: '/records/q-2' })).not.toBe(key)
})

it('通联表换页或排序可保留已挂载页面，换筛选或呼号仍刷新上下文', () => {
  const route = { path: '/qsl-contacts/records', hash: '', query: { callsignId: 'a', page: '1' } }
  const viewKeys = ['page', 'sortBy', 'order']
  const key = auditContextRouteKey(route, viewKeys)
  const nextPage = { ...route, query: { ...route.query, page: '2', sortBy: 'CALL', order: 'ASC' } }
  expect(auditContextRouteKey(nextPage, viewKeys)).toBe(key)
  expect(
    auditContextRouteKey({ ...route, query: { ...route.query, qsoMode: 'SSB' } }, viewKeys),
  ).not.toBe(key)
  expect(
    auditContextRouteKey({ ...route, query: { ...route.query, callsignId: 'b' } }, viewKeys),
  ).not.toBe(key)
})
