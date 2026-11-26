import { readFileSync } from 'node:fs'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import { ModuleKind, transpileModule } from 'typescript'
import { afterEach, expect, it, vi } from 'vitest'
import type { CardDesign, DesignInventory } from './card-api'
import type { EyeballExchange } from './eyeball-api'
import * as eyeballForm from './eyeball-form'
import { writeFailure } from './request-failure'
import { createSubmission } from './submission'
import { useScopedRequest } from './use-scoped-request'
import { useLiveUtcFields } from './use-live-utc-fields'

// Execute this page's real setup without adding a Vue test plugin or a browser DOM.
const filename = 'EyeballExchangeDetail.vue'
const source = readFileSync(new URL(`./views/${filename}`, import.meta.url), 'utf8')
const script = compileScript(parse(source, { filename }).descriptor, { id: filename })
const compiled = transpileModule(script.content, {
  compilerOptions: { module: ModuleKind.CommonJS },
}).outputText
type Command = {
  requestId: string
  exchangeId: string
  exchangeVersion: number
  cardDesignId: string
  designVersion: number
}
interface PageSetup {
  chooseDesign(design: CardDesign): void
  createCard(): Promise<void>
  load(): Promise<void>
  loadStock(): Promise<unknown> | undefined
  design: vue.Ref<CardDesign | undefined>
  inventory: { data: vue.Ref<DesignInventory | undefined> }
  pendingCard: vue.Ref<{ command: Command } | undefined>
  uncertainCard: vue.Ref<boolean>
  canRetryCard: vue.Ref<boolean>
  canEdit: vue.Ref<boolean>
  creating: vue.Ref<boolean>
  error: vue.Ref<string>
}
const scopes: vue.EffectScope[] = []
afterEach(() => scopes.splice(0).forEach((scope) => scope.stop()))
const settle = () => new Promise<void>((resolve) => setImmediate(resolve))
const httpError = (status: number) => ({
  isAxiosError: true,
  response: { status, data: { message: `HTTP ${status}` } },
})

async function openPage() {
  const exchange: EyeballExchange = {
    id: 'exchange-1',
    callsignId: 'radio-a',
    version: 3,
    kind: 'OFFLINE',
    source: null,
    fields: {
      stationCallsign: 'BI1ABC',
      call: 'JA1XYZ',
      exchangeDate: '2026-11-12',
      exchangeTime: '10:20',
      location: null,
      message: null,
    },
    offline: { occasion: '交流会', ownGiving: 'UNKNOWN', partnerGiving: 'UNKNOWN', note: null },
    auditPending: false,
    createdBy: 'operator',
    createdAt: '2026-11-12T10:20:00Z',
    updatedBy: 'operator',
    updatedAt: '2026-11-12T10:20:00Z',
  }
  const selected: CardDesign = {
    cardDesignId: 'design-1',
    callsignId: 'radio-a',
    version: 7,
    name: '眼球卡',
    qsoCapacity: 1,
    totalQuantity: 1,
    usages: { qsl: false, eyeballOnline: false, eyeballOffline: true },
    designVersion: null,
    enabled: true,
    deleted: false,
    auditPending: false,
    image: null,
    createdBy: 'operator',
    createdAt: '2026-11-12T10:20:00Z',
    updatedBy: 'operator',
    updatedAt: '2026-11-12T10:20:00Z',
  }
  const stock = {
    cardDesignId: 'design-1',
    totalQuantity: 1,
    occupied: 0,
    qslOccupied: 0,
    onlineEyeballOccupied: 0,
    offlineEyeballOccupied: 0,
    reserved: 0,
    available: 1,
    creatable: 1,
    anomaly: false,
  }
  const api = {
    get: vi.fn().mockResolvedValue(exchange),
    status: vi.fn().mockResolvedValue(exchange),
    createCard: vi.fn().mockResolvedValue({ cardId: 'saved-card' }),
  }
  const cardApi = {
    designInventory: vi.fn().mockResolvedValue(stock),
    designs: vi.fn().mockResolvedValue({ items: [selected], page: 1, size: 20, total: 1 }),
  }
  const router = { push: vi.fn().mockResolvedValue(undefined) }
  const route = vue.reactive({ params: { exchangeId: 'exchange-1' } })
  const props = vue.reactive({
    instance: {
      callsignId: 'radio-a',
      callsign: 'BI1ABC',
      permissions: { p03Operate: true, p03AuditRecovery: true },
    },
  })
  const unsaved = vi.fn()
  const emit = vi.fn()
  const modules: Record<string, unknown> = {
    vue,
    'vue-router': { useRoute: () => route, useRouter: () => router },
    '@halo-dev/components': { Dialog: {}, Toast: {} },
    '../api': { writeFailure },
    '../card-api': { cardApi },
    '../card-design-usages': {},
    '../eyeball-api': { eyeballApi: api },
    '../eyeball-form': eyeballForm,
    '../eyeball-presentation': {},
    '../submission': { createSubmission },
    '../use-scoped-request': { useScopedRequest },
    '../use-live-utc-fields': { useLiveUtcFields },
    '../use-unsaved-form': { useUnsavedForm: unsaved },
  }
  const exports = {} as { default: { setup: (props: unknown, context: unknown) => PageSetup } }
  new Function('require', 'exports', compiled)((name: string) => {
    if (name.endsWith('.vue')) return { default: {} }
    if (!(name in modules)) throw new Error(`Unexpected page dependency: ${name}`)
    return modules[name]
  }, exports)
  const scope = vue.effectScope()
  scopes.push(scope)
  const page = scope.run(() => exports.default.setup(props, { expose: () => {}, emit }))!
  await settle()
  page.chooseDesign(selected)
  await settle()
  return {
    page,
    api,
    cardApi,
    router,
    props,
    route,
    exchange,
    selected,
    stock,
    unsaved,
    emit,
    dispose: () => scope.stop(),
  }
}

it.each([new Error('response lost'), httpError(503)])(
  '响应丢失后库存耗尽或类型关闭仍重放原完整命令，冻结换款',
  async (failure) => {
    const { page, api, cardApi, router, selected, stock, unsaved } = await openPage()
    api.createCard.mockRejectedValueOnce(failure)
    await page.createCard()
    const first = api.createCard.mock.calls[0]
    expect(first).toEqual([
      'radio-a',
      {
        exchangeId: 'exchange-1',
        exchangeVersion: 3,
        cardDesignId: 'design-1',
        designVersion: 7,
        requestId: expect.any(String),
      },
    ])
    expect(unsaved.mock.calls[0][0].value).toBe(true)
    page.inventory.data.value = { ...stock, available: 0, creatable: 0, occupied: 1 }
    page.design.value = {
      ...selected,
      version: 8,
      usages: { qsl: false, eyeballOnline: false, eyeballOffline: false },
    }
    page.chooseDesign({ ...selected, cardDesignId: 'another-design' })
    await page.loadStock()
    expect(page.design.value?.cardDesignId).toBe('design-1')
    expect(cardApi.designInventory).toHaveBeenCalledTimes(1)
    expect(page.canEdit.value).toBe(false)
    expect(page.canRetryCard.value).toBe(true)
    await page.createCard()
    expect(api.createCard.mock.calls[1]).toEqual(first)
    expect(router.push).toHaveBeenCalledWith({
      name: 'QslCardDetail',
      params: { cardId: 'saved-card' },
      query: { callsignId: 'radio-a', type: 'EYEBALL_OFFLINE', exchangeId: 'exchange-1' },
    })
  },
)

it.each([403, 404])(
  '同实例重读失败 %s 与后续403不会丢弃未知结果的原命令或阻断核对',
  async (status) => {
    const { page, api, emit } = await openPage()
    api.createCard
      .mockRejectedValueOnce(new Error('response lost'))
      .mockRejectedValueOnce(httpError(403))
    await page.createCard()
    const first = api.createCard.mock.calls[0]
    api.get.mockRejectedValueOnce(httpError(status))
    await page.load()
    expect(page.design.value).toBeUndefined()
    expect(page.inventory.data.value).toBeUndefined()
    expect(page.canRetryCard.value).toBe(true)
    await page.createCard()
    expect(emit).not.toHaveBeenCalled()
    expect(page.uncertainCard.value).toBe(true)
    expect(page.canRetryCard.value).toBe(true)
    await page.createCard()
    expect(api.createCard.mock.calls).toEqual([first, first, first])
  },
)

it('首次明确版本冲突允许重读后重新选择，生成当前版本的新命令', async () => {
  const { page, api, exchange, selected } = await openPage()
  api.createCard.mockRejectedValueOnce(httpError(409))
  await page.createCard()
  const firstId = api.createCard.mock.calls[0][1].requestId
  expect(page.pendingCard.value).toBeUndefined()
  api.get.mockResolvedValue({ ...exchange, version: 4 })
  await page.load()
  page.chooseDesign({ ...selected, version: 8 })
  await settle()
  await page.createCard()
  expect(api.createCard.mock.calls[1][1]).toMatchObject({ exchangeVersion: 4, designVersion: 8 })
  expect(api.createCard.mock.calls[1][1].requestId).not.toBe(firstId)
})

it.each(['切换实例', '离开页面'])('%s 后旧建卡响应不能导航或覆盖新页', async (action) => {
  const { page, api, props, router, dispose } = await openPage()
  let finish!: (card: { cardId: string }) => void
  api.createCard.mockImplementationOnce(
    () =>
      new Promise((resolve) => {
        finish = resolve
      }),
  )
  const creating = page.createCard()
  if (action === '切换实例') props.instance.callsignId = 'radio-b'
  else dispose()
  await settle()
  finish({ cardId: 'old-scope-card' })
  await creating
  expect(page.pendingCard.value).toBeUndefined()
  if (action === '切换实例') expect(page.creating.value).toBe(false)
  expect(page.error.value).toBe('')
  expect(router.push).not.toHaveBeenCalled()
})

it('已确认建卡但导航失败时保留命令，重试不会另起新卡', async () => {
  const { page, api, router } = await openPage()
  router.push.mockRejectedValueOnce(new Error('navigation failed'))
  await page.createCard()
  expect(page.error.value).toContain('眼球卡已确认创建')
  expect(page.uncertainCard.value).toBe(false)
  await page.createCard()
  expect(api.createCard.mock.calls[1]).toEqual(api.createCard.mock.calls[0])
})

it('新建仍受库存限制，原命令重试仍要求当前操作权限', async () => {
  const { page, api, props, stock } = await openPage()
  page.inventory.data.value = { ...stock, creatable: 0 }
  await page.createCard()
  expect(api.createCard).not.toHaveBeenCalled()
  page.inventory.data.value = stock
  api.createCard.mockRejectedValueOnce(new Error('response lost'))
  await page.createCard()
  props.instance.permissions.p03Operate = false
  expect(page.canRetryCard.value).toBe(false)
  await page.createCard()
  expect(api.createCard).toHaveBeenCalledTimes(1)
})
