import { readFileSync } from 'node:fs'
import { ModuleKind, ScriptTarget, transpileModule } from 'typescript'
import { afterEach, expect, it, vi } from 'vitest'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import type { TelemetryLogPage, TelemetryReportDetail, TelemetryReportLog } from './telemetry-api'
import { useScopedRequest } from './use-scoped-request'
import { requestFailure } from './request-failure'

const entry = (reportId = 'report-1'): TelemetryReportLog => ({
  reportId,
  siteId: 'site-1',
  siteUrl: 'https://station.example.test',
  receiverUrl: 'https://stats.example.test',
  report: {
    protocolVersion: 2,
    pluginVersion: '3.0.47',
    reportId,
    revision: 3,
    startedAt: '2026-12-07T12:00:00Z',
    completedAt: '2026-12-07T12:00:01Z',
    counts: {
      qsoTotal: 100,
      qsoDeleted: 5,
      paperTotal: 5,
      paperDeleted: 3,
      paperVoided: 4,
      eqslTotal: 8,
      eqslVoided: 2,
    },
  },
  trigger: 'AUTOMATIC',
  createdAt: '2026-12-07T12:00:02Z',
  outcome: 'UNKNOWN',
  finishedAt: null,
  message: '等待确认',
  attemptCount: 1,
  lastAttemptAt: '2026-12-07T12:00:02Z',
  nextRetryAt: null,
})
const reportDetail = (id: string): TelemetryReportDetail => ({
  ...entry(id),
  requestBody: '{ "reportId": "' + id + '", "revision":3 }',
})
const pageResult = (page = 1): TelemetryLogPage => ({
  items: [entry(`report-${page}`)],
  page,
  size: 20,
  total: 22,
  hasNext: page === 1,
  hasPrevious: page > 1,
})
const source = readFileSync(new URL('./components/TelemetryReportLog.vue', import.meta.url), 'utf8')
const script = compileScript(parse(source, { filename: 'TelemetryReportLog.vue' }).descriptor, {
  id: 'telemetry-report-log',
})
const compiled = transpileModule(script.content, {
  compilerOptions: { module: ModuleKind.CommonJS, target: ScriptTarget.ES2022 },
}).outputText
interface State {
  records: ReturnType<typeof useScopedRequest<TelemetryLogPage>>
  detail: ReturnType<typeof useScopedRequest<TelemetryReportDetail>>
  page: vue.Ref<number>
  selectedId: vue.Ref<string | undefined>
  load: () => Promise<void>
  inspect: (id: string) => Promise<void>
  refresh: () => Promise<void>
  retryWait: (item: TelemetryReportLog) => string
  retryCount: (item: TelemetryReportLog) => string
  status: (item: TelemetryReportLog) => string
  close: () => void
}
const disposers: (() => void)[] = []
afterEach(() => {
  disposers.splice(0).forEach((dispose) => dispose())
  vi.useRealTimers()
})
async function flush() {
  for (let i = 0; i < 5; i++) await vue.nextTick()
}
function setup() {
  const props = vue.reactive({ revision: 3 })
  const api = {
    logs: vi.fn(async (page: number) => pageResult(page)),
    log: vi.fn(async (id: string) => reportDetail(id)),
  }
  const dependencies: Record<string, unknown> = {
    vue,
    '@halo-dev/components': {},
    '../request-failure': { requestFailure },
    '../telemetry-api': {
      telemetryApi: api,
      telemetryOutcomeLabels: {},
      telemetryTriggerLabels: {},
    },
    '../use-scoped-request': { useScopedRequest },
    '../use-time-display': { useTimeDisplay: () => ({ timeZone: vue.ref('UTC') }) },
    '../time-display': { displayInstant: vi.fn(), displayTimeText: vi.fn() },
  }
  const exports = {} as { default: { setup: (props: object, context: object) => State } }
  new Function('require', 'exports', compiled)((name: string) => {
    if (name in dependencies) return dependencies[name]
    if (name.endsWith('.vue')) return { default: {} }
    throw new Error(`Unexpected dependency: ${name}`)
  }, exports)
  const scope = vue.effectScope()
  const emit = vi.fn()
  const state = scope.run(() => exports.default.setup(props, { emit, expose() {} }))!
  disposers.push(() => scope.stop())
  return { state, api, props, emit, dispose: () => scope.stop() }
}

it('服务端分页浏览每份报告，状态更新后重读当前页', async () => {
  const { state, api, props } = setup()
  await flush()
  expect(api.logs).toHaveBeenCalledWith(1)
  expect(state.records.data.value?.total).toBe(22)
  state.page.value = 2
  await flush()
  expect(api.logs).toHaveBeenLastCalledWith(2)
  expect(state.records.data.value?.items[0].reportId).toBe('report-2')
  props.revision = 4
  await flush()
  expect(api.logs).toHaveBeenCalledTimes(3)
  expect(api.logs).toHaveBeenLastCalledWith(2)
})

it('重试在同一报告行更新结果，报告编号和全部上报内容保持不变', async () => {
  const { state, api } = setup()
  await flush()
  await state.inspect('report-1')
  expect(state.detail.data.value?.report.counts).toEqual(entry().report.counts)
  expect(state.detail.data.value?.outcome).toBe('UNKNOWN')
  api.logs.mockResolvedValueOnce({
    ...pageResult(),
    items: [
      {
        ...entry(),
        outcome: 'SUCCEEDED',
        finishedAt: '2026-12-07T12:03:00Z',
        message: '接收端已确认',
        attemptCount: 2,
      },
    ],
  })
  await state.refresh()
  expect(state.records.data.value?.items).toHaveLength(1)
  expect(state.detail.data.value?.reportId).toBe('report-1')
  expect(state.detail.data.value?.report).toEqual(entry().report)
  expect(state.detail.data.value?.outcome).toBe('SUCCEEDED')
  expect(state.detail.data.value?.requestBody).toBe(reportDetail('report-1').requestBody)
  expect(state.records.data.value?.items[0]).not.toHaveProperty('requestBody')
  expect(state.detail.data.value?.receiverUrl).toBe('https://stats.example.test')
  expect(state.detail.data.value?.siteUrl).toBe('https://station.example.test')
  expect(state.status(state.detail.data.value!)).toBe('成功')
  expect(state.retryCount(state.detail.data.value!)).toBe('已重试 1 / 3 次')
})

it('倒计时按服务端保存的时间递减，刷新不重置，重试耗尽后明确停止', async () => {
  vi.useFakeTimers()
  vi.setSystemTime(new Date('2026-12-07T12:00:10Z'))
  const { state, api } = setup()
  await flush()
  const pending: TelemetryReportLog = {
    ...entry(),
    outcome: 'FAILED',
    message: '连接失败',
    nextRetryAt: '2026-12-07T12:01:10Z',
  }
  api.logs.mockResolvedValue({ ...pageResult(), items: [pending] })
  await state.load()
  expect(state.retryWait(state.records.data.value!.items[0])).toBe('60 秒后自动重试')
  await vi.advanceTimersByTimeAsync(12_000)
  expect(state.retryWait(state.records.data.value!.items[0])).toBe('48 秒后自动重试')
  await state.load()
  expect(state.retryWait(state.records.data.value!.items[0])).toBe('48 秒后自动重试')
  const final: TelemetryReportLog = { ...pending, attemptCount: 4, nextRetryAt: null }
  expect(state.status(final)).toBe('失败，不再重试')
  expect(state.retryCount(final)).toBe('已重试 3 / 3 次')
  expect(state.retryWait(final)).toBe('')
})

it('等待重试时自动读取结果；成功后停止轮询，离开页面清理计时器', async () => {
  vi.useFakeTimers()
  const { state, api, dispose } = setup()
  await flush()
  api.logs.mockResolvedValue({
    ...pageResult(),
    items: [{ ...entry(), outcome: 'SUCCEEDED', attemptCount: 2 }],
  })
  await vi.advanceTimersByTimeAsync(5000)
  expect(state.records.data.value?.items[0].outcome).toBe('SUCCEEDED')
  expect(api.logs).toHaveBeenCalledTimes(2)
  await vi.advanceTimersByTimeAsync(15_000)
  expect(api.logs).toHaveBeenCalledTimes(2)
  dispose()
  expect(vi.getTimerCount()).toBe(0)
})

it('排队的启动报告显示等待上报，不表示失败或启动新的重试倒计时', () => {
  const { state } = setup()
  const queued: TelemetryReportLog = {
    ...entry(),
    trigger: 'STARTUP',
    attemptCount: 0,
    lastAttemptAt: null,
    nextRetryAt: null,
  }
  expect(state.status(queued)).toBe('等待上报')
  expect(state.retryWait(queued)).toBe('')
  expect(state.retryCount(queued)).toBe('已重试 0 / 3 次')
})

it('关闭详情或切换记录后，旧请求回执不能重新打开旧报告', async () => {
  const { state, api } = setup()
  await flush()
  let finish!: (value: TelemetryReportDetail) => void
  api.log.mockImplementationOnce(() => new Promise((resolve) => (finish = resolve)))
  const previous = state.inspect('report-1')
  await state.inspect('report-2')
  finish(reportDetail('report-1'))
  await previous
  expect(state.selectedId.value).toBe('report-2')
  expect(state.detail.data.value?.reportId).toBe('report-2')
  expect(state.detail.data.value?.requestBody).toBe(reportDetail('report-2').requestBody)
  api.log.mockImplementationOnce(() => new Promise((resolve) => (finish = resolve)))
  const closing = state.inspect('report-3')
  state.close()
  finish(reportDetail('report-3'))
  await closing
  expect(state.selectedId.value).toBeUndefined()
  expect(state.detail.data.value).toBeUndefined()
})

it('日志查询失败明确显示错误，不能用空列表表示从未上报', async () => {
  const { state, api } = setup()
  await flush()
  api.logs.mockRejectedValueOnce(new Error('日志查询失败'))
  await state.load()
  expect(state.records.data.value).toBeUndefined()
  expect(state.records.failure.value?.message).toBe('日志查询失败')
})

it('读取详情时失去超管权限，清空已读取日志并通知父页面撤去敏感内容', async () => {
  const { state, api, emit } = setup()
  await flush()
  api.log.mockRejectedValueOnce({ isAxiosError: true, response: { status: 403 } })
  await state.inspect('report-1')
  expect(state.records.data.value).toBeUndefined()
  expect(state.detail.data.value).toBeUndefined()
  expect(state.selectedId.value).toBeUndefined()
  expect(emit).toHaveBeenCalledWith('access-denied', expect.objectContaining({ forbidden: true }))
})

it('详情不在当前页时，轮询迟到的报文不能覆盖新选记录', async () => {
  const { state, api } = setup()
  await flush()
  await state.inspect('report-2')
  let finish!: (value: TelemetryReportDetail) => void
  api.log.mockImplementationOnce(() => new Promise((resolve) => (finish = resolve)))
  const updating = state.refresh()
  await flush()
  await state.inspect('report-3')
  finish(reportDetail('report-2'))
  await updating
  expect(state.detail.data.value).toEqual(reportDetail('report-3'))
})
