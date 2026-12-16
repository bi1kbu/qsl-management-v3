import { readFileSync } from 'node:fs'
import { ModuleKind, ScriptTarget, transpileModule } from 'typescript'
import { afterEach, expect, it, vi } from 'vitest'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import { requestFailure, writeFailure } from './request-failure'
import { useScopedRequest } from './use-scoped-request'
import type { TelemetryPreview, TelemetrySettings } from './telemetry-api'

const defaults = (): TelemetrySettings => ({
  version: 0,
  receiverUrl: 'https://stats.example.test',
  receiverConfigured: true,
  siteUrl: null,
  currentSiteUrl: 'https://station.example.test',
  siteId: null,
  enabled: false,
  consentProtocolVersion: null,
  included: false,
  revision: 0,
  participationPending: false,
  urlChanged: false,
  auditPending: false,
  pendingReportId: null,
  pendingReportNextRetryAt: null,
  pendingReportAttemptCount: 0,
  scheduleTimeZone: 'Asia/Shanghai',
  nextScheduledAt: null,
  lastScheduledDate: null,
  lastResult: {
    operation: 'NONE',
    outcome: 'NOT_ATTEMPTED',
    at: null,
    message: '',
    reportId: null,
  },
  remoteState: 'UNKNOWN',
})
const participating = (): TelemetrySettings => ({
  ...defaults(),
  version: 8,
  siteId: 'site-a',
  siteUrl: 'https://station.example.test',
  enabled: true,
  consentProtocolVersion: 2,
  included: true,
  revision: 1,
  remoteState: 'ENABLED',
  lastResult: {
    operation: 'PARTICIPATION',
    outcome: 'SUCCEEDED',
    at: '2026-12-07T12:00:00Z',
    message: '已参与',
    reportId: null,
  },
})
const sample: TelemetryPreview = {
  requestBody: '{ "reportId":"preview", "revision":1 }',
  pluginVersion: '3.0.47',
  siteUrl: 'https://station.example.test',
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
}
const failure = (status?: number) => ({
  isAxiosError: true,
  ...(status ? { response: { status, data: { message: `请求失败 ${status}` } } } : {}),
})

const source = readFileSync(new URL('./views/TelemetrySettings.vue', import.meta.url), 'utf8')
const script = compileScript(parse(source, { filename: 'TelemetrySettings.vue' }).descriptor, {
  id: 'telemetry',
})
const compiled = transpileModule(script.content, {
  compilerOptions: { module: ModuleKind.CommonJS, target: ScriptTarget.ES2022 },
}).outputText

interface State {
  saved: ReturnType<typeof useScopedRequest<TelemetrySettings>>
  preview: ReturnType<typeof useScopedRequest<TelemetryPreview>>
  consent: vue.Ref<boolean>
  busy: vue.Ref<boolean>
  error: vue.Ref<string>
  success: vue.Ref<string>
  needsReload: vue.Ref<boolean>
  canParticipate: vue.ComputedRef<boolean>
  canRetry: vue.ComputedRef<boolean>
  load: () => Promise<void>
  inspect: () => Promise<void>
  participate: () => Promise<void>
  stop: (included: boolean) => void
  retry: () => Promise<void>
  retryAudit: () => Promise<void>
}
type Confirmation = { description: string; onConfirm: () => Promise<void> }
const disposers: (() => void)[] = []
afterEach(() => {
  disposers.splice(0).forEach((dispose) => dispose())
  vi.useRealTimers()
})

function setup(initial = defaults()) {
  let mounted = () => Promise.resolve()
  const api = {
    get: vi.fn(async () => initial),
    preview: vi.fn(async () => sample),
    participation: vi.fn(async () => participating()),
    retry: vi.fn(async () => ({ ...participating(), version: 9 })),
    retryAudit: vi.fn(async () => ({ ...participating(), version: 9 })),
  }
  const confirm = vi.fn<(value: Confirmation) => void>()
  const dependencies: Record<string, unknown> = {
    vue: { ...vue, onMounted: (fn: typeof mounted) => (mounted = fn) },
    '@halo-dev/components': { Dialog: { warning: confirm } },
    '../request-failure': { requestFailure, writeFailure },
    '../telemetry-api': { telemetryApi: api, telemetryOutcomeLabels: {} },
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
  const state = scope.run(() => exports.default.setup({}, { expose() {} }))!
  disposers.push(() => scope.stop())
  return { state, api, confirm, mount: () => mounted(), dispose: () => scope.stop() }
}

it('旧授权暂停补办，明确重新同意时提交新范围', async () => {
  const { state, api, mount } = setup({
    ...participating(),
    consentProtocolVersion: null,
    participationPending: true,
  })
  await mount()
  expect(state.canRetry.value).toBe(false)
  expect(state.canParticipate.value).toBe(false)
  state.consent.value = true
  expect(state.canParticipate.value).toBe(true)
  await state.participate()
  expect(api.participation).toHaveBeenCalledWith(
    expect.objectContaining({ consentProtocolVersion: 2, enabled: true, included: true }),
  )
})

it('默认仅读取状态；预览保留删除与作废交叉数量，不触发登记或上报', async () => {
  const { state, api, mount } = setup()
  await mount()
  expect(state.consent.value).toBe(false)
  expect(state.canParticipate.value).toBe(false)
  await state.participate()
  expect(api.participation).not.toHaveBeenCalled()
  await state.inspect()
  expect(state.preview.data.value?.counts).toEqual(sample.counts)
  expect(state.preview.data.value?.requestBody).toBe(sample.requestBody)
  expect(api.preview).toHaveBeenCalledTimes(1)
  expect(api.participation).not.toHaveBeenCalled()
})

it('接收方未配置时，即使勾选同意也不能登记，仍可在本站预览', async () => {
  const { state, api, mount } = setup({
    ...defaults(),
    receiverConfigured: false,
    receiverUrl: null,
  })
  await mount()
  state.consent.value = true
  await state.participate()
  await state.inspect()
  expect(api.participation).not.toHaveBeenCalled()
  expect(api.preview).toHaveBeenCalledTimes(1)
})

it('明确同意后带当前版本和当前网址参与，成功后清除同意勾选', async () => {
  const { state, api, mount } = setup()
  await mount()
  state.consent.value = true
  await state.participate()
  expect(api.participation).toHaveBeenCalledWith({
    version: 0,
    enabled: true,
    consentProtocolVersion: 2,
    included: true,
    confirmSiteUrl: 'https://station.example.test',
  })
  expect(state.saved.data.value?.enabled).toBe(true)
  expect(state.consent.value).toBe(false)
  expect(state.success.value).toContain('已参与')
})

it('网址变化时不允许人工补办旧报告；重新同意后明确确认新网址', async () => {
  const { state, api, mount } = setup({
    ...participating(),
    currentSiteUrl: 'https://new.example.test',
    urlChanged: true,
    pendingReportId: 'report-a',
  })
  await mount()
  await state.retry()
  await state.participate()
  expect(api.retry).not.toHaveBeenCalled()
  expect(api.participation).not.toHaveBeenCalled()
  state.consent.value = true
  await state.participate()
  expect(api.participation).toHaveBeenCalledWith({
    version: 8,
    enabled: true,
    consentProtocolVersion: 2,
    included: true,
    confirmSiteUrl: 'https://new.example.test',
  })
})

it.each([true, false])(
  '退出选项 included=%s 经确认后提交，并区分本站停止和远端待确认',
  async (included) => {
    const { state, api, confirm, mount } = setup(participating())
    await mount()
    api.participation.mockResolvedValueOnce({
      ...participating(),
      version: 9,
      enabled: false,
      included,
      participationPending: true,
      lastResult: {
        operation: 'PARTICIPATION',
        outcome: 'UNKNOWN',
        at: '2026-12-07T12:10:00Z',
        message: '接收端尚未确认',
        reportId: null,
      },
    })
    state.stop(included)
    expect(api.participation).not.toHaveBeenCalled()
    expect(confirm.mock.calls[0][0].description).toContain('保留历史数据')
    expect(confirm.mock.calls[0][0].description).toContain(
      included ? '继续计入公开统计' : '公开统计将不再包含本站',
    )
    await confirm.mock.calls[0][0].onConfirm()
    expect(api.participation).toHaveBeenCalledWith({ version: 8, enabled: false, included })
    expect(state.saved.data.value?.enabled).toBe(false)
    expect(state.saved.data.value?.participationPending).toBe(true)
    expect(state.saved.data.value?.remoteState).toBe('ENABLED')
    expect(state.success.value).toBe('')
    expect(state.canRetry.value).toBe(true)
  },
)

it('已经不统计的站点不能通过停止保留操作重新纳入，必须重新明确同意', async () => {
  const { state, api, confirm, mount } = setup({
    ...participating(),
    enabled: false,
    included: false,
    remoteState: 'EXCLUDED',
  })
  await mount()
  state.stop(true)
  expect(confirm).not.toHaveBeenCalled()
  await state.participate()
  expect(api.participation).not.toHaveBeenCalled()
  state.consent.value = true
  await state.participate()
  expect(api.participation).toHaveBeenCalledWith(
    expect.objectContaining({ enabled: true, included: true }),
  )
})

it.each([true, false])(
  '恢复的停止决定与接收端冲突时，可明确确认原统计选择 %s',
  async (included) => {
    const value: TelemetrySettings = {
      ...participating(),
      version: 14,
      enabled: false,
      included,
      participationPending: true,
      lastResult: { ...participating().lastResult, outcome: 'PAUSED', message: '接收端状态较新' },
    }
    const { state, api, confirm, mount } = setup(value)
    await mount()
    state.stop(included)
    expect(confirm).toHaveBeenCalledTimes(1)
    await confirm.mock.calls[0][0].onConfirm()
    expect(api.participation).toHaveBeenCalledWith({ version: 14, enabled: false, included })
  },
)

it.each([409, 503, undefined])('写入失败 %s 后要求重新读取，不用旧版本继续提交', async (status) => {
  const { state, api, mount } = setup()
  await mount()
  state.consent.value = true
  api.participation.mockRejectedValueOnce(failure(status))
  await state.participate()
  expect(state.error.value).not.toBe('')
  expect(state.success.value).toBe('')
  expect(state.needsReload.value).toBe(true)
  await state.participate()
  expect(api.participation).toHaveBeenCalledTimes(1)
  api.get.mockResolvedValueOnce({ ...defaults(), version: 11 })
  await state.load()
  state.consent.value = true
  await state.participate()
  expect(api.participation).toHaveBeenLastCalledWith(expect.objectContaining({ version: 11 }))
})

it('失去权限后清除参与状态和数量预览，不继续执行写入', async () => {
  const { state, api, mount } = setup()
  await mount()
  await state.inspect()
  state.consent.value = true
  api.participation.mockRejectedValueOnce(failure(403))
  await state.participate()
  expect(state.saved.data.value).toBeUndefined()
  expect(state.preview.data.value).toBeUndefined()
  expect(state.saved.failure.value?.forbidden).toBe(true)
  await state.participate()
  expect(api.participation).toHaveBeenCalledTimes(1)
})

it('报告等待自动重试时不允许手动补办；参与状态仍可补办', async () => {
  const { state, api, mount } = setup({ ...participating(), pendingReportId: 'report-a' })
  await mount()
  await state.retry()
  expect(api.retry).not.toHaveBeenCalled()
  state.saved.data.value = { ...participating(), participationPending: true }
  await state.retry()
  expect(api.retry).toHaveBeenCalledWith(8)
  expect(api.preview).not.toHaveBeenCalled()
  state.saved.data.value = { ...participating(), auditPending: true }
  await state.retry()
  expect(api.retry).toHaveBeenCalledTimes(1)
  await state.retryAudit()
  expect(api.retryAudit).toHaveBeenCalledWith(8)
})

it('轮询发现网址变化后清除原勾选，不用旧同意登记新网址', async () => {
  vi.useFakeTimers()
  const previous = { ...participating(), consentProtocolVersion: null }
  const { state, api, mount } = setup(previous)
  await mount()
  state.consent.value = true
  expect(state.canParticipate.value).toBe(true)
  api.get.mockResolvedValueOnce({ ...previous, currentSiteUrl: 'https://moved.example.test' })
  await vi.advanceTimersByTimeAsync(5000)
  expect(state.consent.value).toBe(false)
  await state.participate()
  expect(api.participation).not.toHaveBeenCalled()
})

it('报告自动重试结束后刷新当前状态，不主动提交任何报告', async () => {
  vi.useFakeTimers()
  const { state, api, mount, dispose } = setup({
    ...participating(),
    pendingReportId: 'report-a',
    pendingReportAttemptCount: 1,
    pendingReportNextRetryAt: '2026-12-07T12:01:00Z',
  })
  await mount()
  expect(state.canRetry.value).toBe(false)
  api.get.mockResolvedValueOnce({ ...participating(), version: 12 })
  await vi.advanceTimersByTimeAsync(5000)
  expect(state.saved.data.value?.version).toBe(12)
  expect(api.retry).not.toHaveBeenCalled()
  dispose()
  expect(vi.getTimerCount()).toBe(0)
})

it('确认弹窗打开后状态被刷新，旧退出决定不按过时版本提交', async () => {
  const { state, api, confirm, mount } = setup(participating())
  await mount()
  state.stop(false)
  api.get.mockResolvedValueOnce({ ...participating(), version: 12 })
  await state.load()
  await confirm.mock.calls[0][0].onConfirm()
  expect(api.participation).not.toHaveBeenCalled()
})

it('离开页面后，迟到的成功回执不重新填充已清理状态', async () => {
  const { state, api, mount, dispose } = setup()
  await mount()
  state.consent.value = true
  let finish!: (value: TelemetrySettings) => void
  api.participation.mockImplementationOnce(() => new Promise((resolve) => (finish = resolve)))
  const pending = state.participate()
  dispose()
  finish({ ...participating(), version: 9 })
  await pending
  expect(state.saved.data.value).toBeUndefined()
  expect(state.success.value).toBe('')
})
