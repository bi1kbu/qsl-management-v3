import { readFileSync } from 'node:fs'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import { ModuleKind, transpileModule } from 'typescript'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import type { Qso } from './api'
import type { EqslCard, EqslPrepareInput, EqslTask } from './eqsl-delivery-api'
import { requestFailure, writeFailure } from './request-failure'
import { createSubmission } from './submission'
import { commandMustKeepOriginal } from './received-card-api'
import { useScopedRequest } from './use-scoped-request'
import { useEqslPreview } from './use-eqsl-preview'
import { cardListQuery } from './card-navigation'

const scopes: vue.EffectScope[] = []
beforeEach(() => vi.useFakeTimers())
afterEach(() => {
  scopes.splice(0).forEach((scope) => scope.stop())
  vi.useRealTimers()
})
const settle = async () => {
  await vue.nextTick()
  await Promise.resolve()
  await vue.nextTick()
}
const failure = (status: number) => ({
  isAxiosError: true,
  response: { status, data: { message: `HTTP ${status}` } },
})
function setup<T>(file: string, api: object, modules: Record<string, unknown> = {}) {
  const filename = `${file}.vue`
  const source = readFileSync(new URL(`./${filename}`, import.meta.url), 'utf8')
  const script = compileScript(parse(source, { filename }).descriptor, { id: filename })
  const compiled = transpileModule(script.content, {
    compilerOptions: { module: ModuleKind.CommonJS },
  }).outputText
  const props = vue.reactive({
    instance: {
      callsignId: 'radio-a',
      blocked: false,
      permissions: { p03Operate: true, p03Manage: true },
    },
  })
  const emit = vi.fn()
  const router = { push: vi.fn() }
  const dependencies: Record<string, unknown> = {
    vue: { ...vue, onMounted: () => {} },
    'vue-router': {
      useRoute: () => ({ params: { taskId: 'task-a', cardId: 'card-a' }, query: {} }),
      useRouter: () => router,
    },
    '@halo-dev/components': { Dialog: {} },
    '../api': { requestFailure, writeFailure },
    '../eqsl-delivery-api': { eqslDeliveryApi: api },
    '../qso-query-api': { qsoQueryApi: {} },
    '../qso-query': {},
    '../use-scoped-request': { useScopedRequest },
    '../use-eqsl-preview': { useEqslPreview },
    '../use-unsaved-form': { useUnsavedForm: () => {} },
    '../submission': { createSubmission },
    '../received-card-api': { commandMustKeepOriginal },
    '../time-display': {},
    '../use-time-display': { useTimeDisplay: () => ({ timeZone: vue.ref('UTC') }) },
    '../card-navigation': { cardListQuery },
    ...modules,
  }
  const exports = {} as { default: { setup: (props: unknown, context: unknown) => T } }
  new Function('require', 'exports', compiled)((name: string) => {
    if (name.endsWith('.vue')) return { default: {} }
    if (!(name in dependencies)) throw new Error(`Unexpected dependency ${name}`)
    return dependencies[name]
  }, exports)
  const scope = vue.effectScope()
  scopes.push(scope)
  const page = scope.run(() => exports.default.setup(props, { expose: () => {}, emit }))!
  return { page, props, emit, router, scope }
}
const task: EqslTask = {
  taskId: 'task-a',
  callsignId: 'radio-a',
  version: 1,
  businessRevision: 'rev-a',
  state: 'DRAFT',
  createdBy: 'sender',
  createdAt: '2026-11-24T00:00:00Z',
  runner: null,
  confirmedAt: null,
  reason: null,
  counts: {
    total: 1,
    waiting: 1,
    generated: 0,
    sending: 0,
    accepted: 0,
    failed: 0,
    unknown: 0,
    skipped: 0,
  },
  auditPending: false,
  canConfirm: true,
  canContinue: false,
  canPause: false,
}

interface SendPage {
  canRead: vue.Ref<boolean>
  canCreate: vue.Ref<boolean>
  loadTasks(): Promise<unknown> | void
  loadQsos(): Promise<unknown> | void
  selected: vue.Ref<{ qso: Qso; address: string; confirmed: boolean }[]>
  imageTemplate: vue.Ref<{ id: string; name: string } | undefined>
  mailTemplate: vue.Ref<{ id: string; name: string } | undefined>
  locked: vue.Ref<boolean>
  pending: vue.Ref<EqslPrepareInput | undefined>
  changeAddress(index: number, value: string): void
  prepare(): Promise<void>
}
it('封锁实例保留既有任务读取，停止新通联与制卡请求', async () => {
  const api = { tasks: vi.fn().mockResolvedValue({ items: [], page: 1, size: 20, total: 0 }) }
  const qsoApi = { list: vi.fn() }
  const { page, props } = setup<SendPage>('views/EqslSend', api, {
    '../qso-query-api': { qsoQueryApi: qsoApi },
  })
  Object.assign(props.instance, { blocked: true })
  Object.assign(props.instance.permissions, {
    p03Operate: false,
    p03Manage: false,
    canContinueCards: true,
  })
  expect(page.canRead.value).toBe(true)
  expect(page.canCreate.value).toBe(false)
  await page.loadTasks()
  await page.loadQsos()
  expect(api.tasks).toHaveBeenCalledTimes(1)
  expect(qsoApi.list).not.toHaveBeenCalled()
})
it('发卡任务结果未知时冻结全部QSO与邮箱，再次403仍以原请求重试', async () => {
  const api = { prepare: vi.fn().mockResolvedValue(task) }
  const { page, router, emit } = setup<SendPage>('views/EqslSend', api)
  page.selected.value = [
    { qso: { qsoId: 'qso-a' } as Qso, address: 'first@example.invalid', confirmed: true },
  ]
  page.imageTemplate.value = { id: 'image-a', name: '图片' }
  page.mailTemplate.value = { id: 'mail-a', name: '邮件' }
  api.prepare.mockRejectedValueOnce(failure(503))
  await page.prepare()
  expect(page.locked.value).toBe(true)
  const original = api.prepare.mock.calls[0]![1]
  page.selected.value[0]!.address = 'second@example.invalid'
  page.imageTemplate.value.id = 'image-b'
  api.prepare.mockRejectedValueOnce(failure(403))
  await page.prepare()
  expect(emit).not.toHaveBeenCalled()
  await page.prepare()
  expect(api.prepare.mock.calls.map((call) => call[1])).toEqual([original, original, original])
  expect(page.pending.value).toBeUndefined()
  expect(router.push).toHaveBeenCalledWith(expect.objectContaining({ name: 'QslEqslTask' }))
})
it('变更收件地址立即撤销该条确认，未确认不能建立任务', async () => {
  const api = { prepare: vi.fn() }
  const { page } = setup<SendPage>('views/EqslSend', api)
  page.selected.value = [
    { qso: { qsoId: 'qso-a' } as Qso, address: 'first@example.invalid', confirmed: true },
  ]
  page.imageTemplate.value = { id: 'image-a', name: '图片' }
  page.mailTemplate.value = { id: 'mail-a', name: '邮件' }
  page.changeAddress(0, 'second@example.invalid')
  await page.prepare()
  expect(page.selected.value[0]!.confirmed).toBe(false)
  expect(api.prepare).not.toHaveBeenCalled()
})

interface TaskPage {
  load(): Promise<void>
  act(action: 'confirm' | 'continue'): Promise<void>
  reviewed: vue.Ref<boolean>
  needsReload: vue.Ref<boolean>
  task: ReturnType<typeof useScopedRequest<EqslTask>>
}
it('确认请求响应未知后只能先回读状态，不自动重复确认', async () => {
  const api = {
    task: vi.fn().mockResolvedValue(task),
    items: vi.fn().mockResolvedValue({ items: [], page: 1, size: 100, total: 0 }),
    taskAction: vi.fn().mockRejectedValue(failure(503)),
  }
  const { page } = setup<TaskPage>('views/EqslTask', api)
  await page.load()
  page.reviewed.value = true
  await page.act('confirm')
  expect(page.needsReload.value).toBe(true)
  await page.act('confirm')
  expect(api.taskAction).toHaveBeenCalledTimes(1)
  api.task.mockResolvedValue({ ...task, state: 'RUNNING', canConfirm: false })
  await page.load()
  expect(page.task.data.value?.state).toBe('RUNNING')
  expect(page.needsReload.value).toBe(false)
})
it('离开任务页后迟到轮询响应不恢复数据或继续轮询', async () => {
  const api = {
    task: vi.fn().mockResolvedValue({ ...task, state: 'RUNNING' }),
    items: vi.fn().mockResolvedValue({ items: [], page: 1, size: 100, total: 0 }),
  }
  const { page, scope } = setup<TaskPage>('views/EqslTask', api)
  await page.load()
  let finish!: (value: EqslTask) => void
  api.task.mockImplementationOnce(
    () =>
      new Promise((resolve) => {
        finish = resolve
      }),
  )
  vi.advanceTimersByTime(3000)
  scope.stop()
  finish({ ...task, state: 'RUNNING' })
  await settle()
  expect(page.task.data.value).toBeUndefined()
  vi.advanceTimersByTime(10000)
  expect(api.task).toHaveBeenCalledTimes(2)
})

it('离开任务页时确认响应迟到不会启动后台轮询', async () => {
  let finish!: (value: EqslTask) => void
  const api = {
    task: vi.fn().mockResolvedValue(task),
    items: vi.fn().mockResolvedValue({ items: [], page: 1, size: 100, total: 0 }),
    taskAction: vi.fn().mockImplementation(
      () =>
        new Promise((resolve) => {
          finish = resolve
        }),
    ),
  }
  const { page, scope } = setup<TaskPage>('views/EqslTask', api)
  await page.load()
  page.reviewed.value = true
  const pending = page.act('confirm')
  scope.stop()
  finish({ ...task, state: 'RUNNING', canConfirm: false })
  await pending
  expect(page.task.data.value).toBeUndefined()
  vi.advanceTimersByTime(10000)
  expect(api.task).toHaveBeenCalledTimes(1)
  expect(api.items).toHaveBeenCalledTimes(1)
})

interface CardPage {
  load(): Promise<void>
  execute(kind: 'send' | 'rebuild'): Promise<void>
  mailTemplate: vue.Ref<{ id: string; name: string } | undefined>
  imageTemplate: vue.Ref<{ id: string; name: string } | undefined>
  address: vue.Ref<string>
  confirmedAddress: vue.Ref<boolean>
  confirmDuplicateRisk: vue.Ref<boolean>
  sendReady: vue.Ref<boolean>
  pending: vue.Ref<unknown>
}
const card = {
  cardId: 'card-a',
  version: 1,
  businessRevision: 'rev-a',
  canSend: true,
  canRebuild: false,
  auditPending: false,
  attempts: [{ state: 'UNKNOWN' }],
} as EqslCard
it('未知历史须人工确认重复风险；发送任务未知结果重试固定原命令', async () => {
  const api = { card: vi.fn().mockResolvedValue(card), send: vi.fn().mockResolvedValue(task) }
  const { page } = setup<CardPage>('views/EqslCardDetail', api)
  await page.load()
  page.mailTemplate.value = { id: 'mail-a', name: '邮件' }
  page.address.value = 'first@example.invalid'
  await settle()
  page.confirmedAddress.value = true
  await page.execute('send')
  expect(api.send).not.toHaveBeenCalled()
  page.confirmDuplicateRisk.value = true
  api.send.mockRejectedValueOnce(failure(503))
  await page.execute('send')
  const original = api.send.mock.calls[0]![2]
  expect(original.confirmDuplicateRisk).toBe(true)
  page.address.value = 'second@example.invalid'
  await settle()
  await page.execute('send')
  expect(api.send.mock.calls.map((call) => call[2])).toEqual([original, original])
})

it('QRZ候选查询只呈现证据，不自动选第一个邮箱', async () => {
  const candidates = {
    callsign: 'TEST1',
    method: 'WEB',
    candidates: {
      source: 'PROVIDED_HTML',
      candidates: [
        {
          address: 'first@example.invalid',
          evidence: [
            {
              section: '联系',
              originalValue: 'first@example.invalid',
              context: 'synthetic context',
              location: 'HTML_VISIBLE_TEXT',
            },
          ],
        },
      ],
      notices: [],
    },
  }
  const api = { candidates: vi.fn().mockResolvedValue(candidates) }
  const filename = 'EqslRecipientInput.vue'
  const source = readFileSync(new URL(`./components/${filename}`, import.meta.url), 'utf8')
  const script = compileScript(parse(source, { filename }).descriptor, { id: filename })
  const compiled = transpileModule(script.content, {
    compilerOptions: { module: ModuleKind.CommonJS },
  }).outputText
  const exports = {} as {
    default: {
      setup: (
        props: unknown,
        context: unknown,
      ) => {
        lookup(): Promise<void>
        result: ReturnType<typeof useScopedRequest<typeof candidates>>
      }
    }
  }
  new Function('require', 'exports', compiled)(
    (name: string) =>
      name === 'vue'
        ? vue
        : name === '../eqsl-qrz-api'
          ? { eqslQrzApi: api }
          : name === '../use-scoped-request'
            ? { useScopedRequest }
            : {},
    exports,
  )
  const scope = vue.effectScope()
  scopes.push(scope)
  const emit = vi.fn()
  const props = vue.reactive({
    callsignId: 'radio-a',
    callsign: 'TEST1',
    modelValue: '',
    disabled: false,
  })
  const page = scope.run(() => exports.default.setup(props, { expose: () => {}, emit }))!
  await page.lookup()
  expect(page.result.data.value).toEqual(candidates)
  expect(emit).not.toHaveBeenCalled()
  props.callsign = 'TEST2'
  expect(page.result.data.value).toBeUndefined()
})
