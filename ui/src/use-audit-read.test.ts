import { effectScope } from 'vue'
import { beforeEach, expect, it, vi } from 'vitest'
import { auditApi, type AuditSummaryPage, type AuditViewQuery } from './audit-api'
import { useAuditRead } from './use-audit-read'

vi.mock('./audit-api', () => ({ auditApi: { summaries: vi.fn() } }))
const read = vi.mocked(auditApi.summaries)
const query: AuditViewQuery = {
  from: '2026-11-01',
  to: '2026-11-02',
  page: 1,
  size: 2,
  order: 'DESC',
}
const value: AuditSummaryPage = {
  from: query.from,
  to: query.to,
  zone: 'UTC',
  page: 1,
  size: 2,
  total: 3,
  complete: true,
  order: 'DESC',
  loadedAt: '2026-11-02T01:00:00Z',
  items: ['c', 'b', 'a'].map((id, index) => ({
    shardName: 'audit-2026-11-02',
    entryIndex: 2 - index,
    id,
    occurredAt: '2026-11-01T00:00:00Z',
    actor: index === 1 ? 'bob' : 'alice',
    resource: 'Qso',
    objectId: id,
    action: 'UPDATE',
    callsignId: 'mine',
    changeCount: 1,
  })),
}
beforeEach(() => {
  read.mockReset().mockResolvedValue(value)
})

it('完整范围只读取一次；分页、筛选放宽和正倒序均覆盖全部摘要，不改缓存原顺序', async () => {
  const scope = effectScope()
  const state = scope.run(useAuditRead)!
  await state.load({ ...query, actor: ' bob ' }, 'mine')
  expect(state.data.value?.items.map((item) => item.id)).toEqual(['b'])
  expect(state.data.value?.total).toBe(1)
  await state.load({ ...query, page: 2 }, 'mine')
  expect(state.data.value?.items.map((item) => item.id)).toEqual(['a'])
  expect(state.data.value?.total).toBe(3)
  await state.load({ ...query, order: 'ASC' }, 'mine')
  expect(state.data.value?.items.map((item) => item.id)).toEqual(['a', 'b'])
  await state.load(query, 'mine')
  expect(state.data.value?.items.map((item) => item.id)).toEqual(['c', 'b'])
  expect(read).toHaveBeenCalledTimes(1)
  expect(value.items.map((item) => item.id)).toEqual(['c', 'b', 'a'])
  scope.stop()
})

it('完整摘要中的关键词跨字段匹配，并与精确条件叠加后分页', async () => {
  read.mockResolvedValue({
    ...value,
    items: [
      { ...value.items[0], actor: 'target' },
      { ...value.items[1], objectId: 'target' },
      { ...value.items[2], resource: 'target', action: 'CREATE' },
    ],
  })
  const scope = effectScope()
  const state = scope.run(useAuditRead)!
  await state.load({ ...query, keyword: ' aRGe ', action: 'UPDATE', size: 1, page: 2 }, 'mine')
  expect(state.data.value?.total).toBe(2)
  expect(state.data.value?.items.map((item) => item.id)).toEqual(['b'])
  await state.load({ ...query, keyword: 'missing' }, 'mine')
  expect(state.data.value?.total).toBe(0)
  expect(read).toHaveBeenCalledTimes(1)
  scope.stop()
})

it('超限明确使用服务端页，翻页筛选排序都重新读取且不再对单页二次筛选', async () => {
  const page = { ...value, complete: false, items: value.items.slice(0, 2), total: 5000 }
  read.mockResolvedValue(page)
  const scope = effectScope()
  const state = scope.run(useAuditRead)!
  await state.load(query, 'mine')
  await state.load({ ...query, actor: 'nobody', order: 'ASC', page: 2 }, 'mine')
  expect(read).toHaveBeenCalledTimes(2)
  expect(state.data.value).toEqual(page)
  scope.stop()
})

it('刷新、实例、日期和固定对象变更重新读取；空范围也可以缓存', async () => {
  read.mockResolvedValue({ ...value, items: [], total: 0 })
  const scope = effectScope()
  const state = scope.run(useAuditRead)!
  await state.load(query, 'mine')
  await state.load({ ...query, action: 'CREATE' }, 'mine')
  expect(read).toHaveBeenCalledTimes(1)
  await state.load(query, 'mine', true)
  await state.load(query, 'other')
  await state.load({ ...query, from: '2026-10-01' }, 'other')
  await state.load({ ...query, fixedResource: 'Qso', fixedObjectId: 'a' }, 'other')
  await state.load({ ...query, fixedResource: 'Qso', fixedObjectId: 'b' }, 'other')
  await state.load({ ...query, callsignId: 'site-selected' })
  expect(read).toHaveBeenCalledTimes(7)
  scope.stop()
})

it('慢旧请求及离页后的响应不能回填缓存，主动清除也丢弃缓存', async () => {
  const scope = effectScope()
  const state = scope.run(useAuditRead)!
  let finish!: (result: AuditSummaryPage) => void
  read.mockImplementationOnce(
    () =>
      new Promise((resolve) => {
        finish = resolve
      }),
  )
  const pending = state.load(query, 'old')
  await state.load(query, 'new')
  finish({ ...value, items: [], total: 0 })
  await pending
  await state.load(query, 'new')
  expect(state.data.value?.total).toBe(3)
  expect(read).toHaveBeenCalledTimes(2)
  state.clear()
  await state.load(query, 'new')
  expect(read).toHaveBeenCalledTimes(3)
  read.mockImplementationOnce(
    () =>
      new Promise((resolve) => {
        finish = resolve
      }),
  )
  const leaving = state.load(query, 'new', true)
  scope.stop()
  finish(value)
  await leaving
  expect(state.data.value).toBeUndefined()
  expect(state.loading.value).toBe(false)
})

it('刷新失权后不复用原缓存或伪造空结果', async () => {
  const scope = effectScope()
  const state = scope.run(useAuditRead)!
  await state.load(query, 'mine')
  read.mockRejectedValue({ isAxiosError: true, response: { status: 403 } })
  await state.load(query, 'mine', true)
  expect(state.data.value).toBeUndefined()
  expect(state.failure.value?.forbidden).toBe(true)
  await state.load(query, 'mine')
  expect(read).toHaveBeenCalledTimes(3)
  expect(state.data.value).toBeUndefined()
  scope.stop()
})
