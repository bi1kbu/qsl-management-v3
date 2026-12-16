import { readFileSync } from 'node:fs'
import { ModuleKind, ScriptTarget, transpileModule } from 'typescript'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import type { CallsignInstance } from './api'
import { writeFailure } from './request-failure'
import * as preissued from './preissued-card-api'
import * as recovery from './preissued-batch-recovery'
import { useScopedRequest } from './use-scoped-request'

vi.mock('@halo-dev/api-client', () => ({ axiosInstance: {} }))
const id = 'eye-blank-aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa'
const secondId = 'eye-blank-bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb'
const blankCard = () =>
  ({
    cardId: id,
    version: 3,
    callsignId: 'station-a',
    cardDesignId: 'design-a',
    designName: '空白卡',
    released: false,
    deleted: false,
    voiding: null,
    preissue: { requestId: 'batch', digest: 'digest', quantity: 2, index: 1, issue: null },
  }) as preissued.PreissuedCard
const issuedCard = () => ({
  ...blankCard(),
  preissue: {
    ...blankCard().preissue!,
    issue: { requestId: 'issue', digest: 'digest', actor: 'alice', at: '2026-12-08T00:00:00Z' },
  },
})
const requestError = (status?: number) => ({
  isAxiosError: true,
  ...(status ? { response: { status, data: { message: `请求 ${status}` } } } : {}),
})
const stored = new Map<string, string>()
const disposers: (() => void)[] = []
beforeEach(() => {
  stored.clear()
  vi.stubGlobal('sessionStorage', {
    getItem: (key: string) => stored.get(key) ?? null,
    setItem: (key: string, value: string) => stored.set(key, value),
    removeItem: (key: string) => stored.delete(key),
  })
})
afterEach(() => {
  disposers.splice(0).forEach((stop) => stop())
  vi.unstubAllGlobals()
})

const source = readFileSync(new URL('./views/PreissuedCards.vue', import.meta.url), 'utf8')
const script = compileScript(parse(source, { filename: 'PreissuedCards.vue' }).descriptor, {
  id: 'preissued',
})
const compiled = transpileModule(script.content, {
  compilerOptions: { module: ModuleKind.CommonJS, target: ScriptTarget.ES2022 },
}).outputText
interface State {
  designId: vue.Ref<string>
  quantity: vue.Ref<string>
  pendingBatch: vue.Ref<preissued.PreissueInput | undefined>
  batchFailure: vue.Ref<string>
  pendingIssue: vue.Ref<{ cardId: string; input: preissued.IssuePreissuedInput } | undefined>
  selected: ReturnType<typeof useScopedRequest<preissued.PreissuedCard>>
  cardNumber: vue.Ref<string>
  call: vue.Ref<string>
  method: vue.Ref<string>
  confirmed: vue.Ref<boolean>
  date: vue.Ref<string>
  time: vue.Ref<string>
  automaticTime: vue.Ref<boolean>
  activityId: vue.Ref<string>
  issueFailure: vue.Ref<string>
  match: ReturnType<typeof useScopedRequest<preissued.PreissueActivityMatch>>
  lookup: (raw?: string) => Promise<void>
  createBatch: () => Promise<void>
  issue: () => Promise<void>
}
async function flush() {
  for (let i = 0; i < 8; i++) await vue.nextTick()
}
function setup() {
  const instance = vue.reactive({
    callsignId: 'station-a',
    callsign: 'BI1ABC',
    blocked: false,
    permissions: { p03Operate: true, canContinueCards: true },
  }) as CallsignInstance
  const matchResult = {
    date: '2026-12-08',
    activity: { id: 'daily', name: '日常换卡' },
    candidates: [],
  }
  const api = {
    list: vi.fn().mockResolvedValue({ items: [], page: 1, size: 20, total: 0 }),
    get: vi.fn().mockResolvedValue(blankCard()),
    create: vi.fn(),
    issue: vi.fn().mockResolvedValue(issuedCard()),
    activityMatch: vi.fn().mockResolvedValue(matchResult),
    inspectBatch: vi.fn(),
  }
  const deps: Record<string, unknown> = {
    vue,
    'vue-router': { useRoute: () => ({ query: {} }) },
    '@halo-dev/components': { Toast: { success: vi.fn() }, Dialog: { warning: vi.fn() } },
    '@halo-dev/ui-shared': {
      stores: { currentUser: () => ({ currentUser: { user: { metadata: { name: 'alice' } } } }) },
    },
    '../api': { writeFailure },
    '../card-api': {
      cardApi: {
        designs: vi.fn().mockResolvedValue({
          items: [{ cardDesignId: 'design-a', version: 9 }],
          page: 1,
          size: 20,
          total: 1,
        }),
        designInventory: vi.fn().mockResolvedValue({ creatable: 100 }),
      },
    },
    '../eyeball-api': { eyeballApi: { activities: vi.fn().mockResolvedValue([]) } },
    '../preissued-card-api': { ...preissued, preissuedCardApi: api },
    '../preissued-batch-recovery': recovery,
    '../save-download': { saveFile: vi.fn() },
    '../use-scoped-request': { useScopedRequest },
    '../use-unsaved-form': { useUnsavedForm: vi.fn() },
  }
  const exports = {} as { default: { setup: (props: object, context: object) => State } }
  new Function('require', 'exports', compiled)((name: string) => {
    if (name in deps) return deps[name]
    if (name.endsWith('.vue')) return { default: {} }
    throw new Error(`Unexpected dependency: ${name}`)
  }, exports)
  const scope = vue.effectScope()
  const state = scope.run(() =>
    exports.default.setup({ instance }, { emit: vi.fn(), expose() {} }),
  )!
  disposers.push(() => scope.stop())
  return { state, api, instance, stop: () => scope.stop() }
}
async function readyIssue(state: State) {
  await state.lookup(id)
  await flush()
  state.call.value = 'JA1ABC'
  state.method.value = 'HANDWRITTEN'
  state.confirmed.value = true
}

it('批量结果未知、重试库存冲突和刷新均保留同一请求，切换操作者不复用', async () => {
  const first = setup()
  await flush()
  first.state.designId.value = 'design-a'
  first.state.quantity.value = '2'
  await flush()
  first.api.create.mockRejectedValueOnce(requestError()).mockRejectedValueOnce(requestError(409))
  await first.state.createBatch()
  const original = { ...first.state.pendingBatch.value! }
  expect(recovery.readPreissuedBatch('alice', 'station-a')).toEqual(original)
  expect(recovery.readPreissuedBatch('bob', 'station-a')).toBeUndefined()
  await first.state.createBatch()
  expect(first.state.pendingBatch.value).toEqual(original)
  first.stop()
  const resumed = setup()
  await flush()
  resumed.api.create.mockResolvedValue({
    items: [blankCard()],
    quantity: 2,
    complete: true,
    failure: null,
  })
  await resumed.state.createBatch()
  expect(resumed.api.create).toHaveBeenCalledWith('station-a', original)
  expect(recovery.readPreissuedBatch('alice', 'station-a')).toBeUndefined()
})

it('首次明确拒绝且尚未写入的批次可以重新填写', async () => {
  const { state, api } = setup()
  await flush()
  state.designId.value = 'design-a'
  state.quantity.value = '2'
  await flush()
  api.create.mockRejectedValue(requestError(409))
  await state.createBatch()
  expect(state.pendingBatch.value).toBeUndefined()
  expect(stored.size).toBe(0)
})

it('自动时间发送空值由提交端取时，未知结果重试保留原内容和请求标识', async () => {
  const { state, api } = setup()
  await readyIssue(state)
  api.issue.mockRejectedValueOnce(requestError()).mockResolvedValueOnce(issuedCard())
  await state.issue()
  const original = JSON.parse(JSON.stringify(api.issue.mock.calls[0][2]))
  expect(original).toMatchObject({ date: null, time: null, activityId: null, call: 'JA1ABC' })
  state.call.value = 'JA2XYZ'
  await state.issue()
  expect(api.issue.mock.calls[1][2]).toEqual(original)
  expect(state.pendingIssue.value).toBeUndefined()
  expect(stored.size).toBe(0)
})

it('手工日期、时间和活动保持人工选择，不被活动预设替换', async () => {
  const { state, api } = setup()
  await readyIssue(state)
  state.automaticTime.value = false
  await flush()
  state.date.value = '2026-11-30'
  state.time.value = '23:59:10'
  state.activityId.value = 'event-a'
  await flush()
  await state.issue()
  expect(api.issue.mock.calls[0][2]).toMatchObject({
    date: '2026-11-30',
    time: '23:59:10',
    activityId: 'event-a',
  })
})

it('UTC跨日提交前重查活动，不被昨日多项匹配锁住', async () => {
  const { state, api } = setup()
  await readyIssue(state)
  state.match.data.value = {
    date: '2026-12-07',
    activity: null,
    candidates: [
      { id: 'a', name: 'A' },
      { id: 'b', name: 'B' },
    ],
  }
  await state.issue()
  expect(api.issue).toHaveBeenCalledOnce()
  expect(api.issue.mock.calls[0][2].activityId).toBeNull()
})

it('修改卡号立即撤销旧卡确认，不能把资料绑定到先前读出的卡', async () => {
  const { state, api } = setup()
  await readyIssue(state)
  state.cardNumber.value = secondId
  await state.issue()
  expect(state.selected.data.value).toBeUndefined()
  expect(state.confirmed.value).toBe(false)
  expect(api.issue).not.toHaveBeenCalled()
})

it('相机和扫码枪只接受完整预制卡号，拒绝网址和旧卡号', () => {
  expect(preissued.scannedPreissuedCardId(` ${id}\r\n`)).toBe(id)
  for (const value of ['OLD-123', `https://example.test/${id}`, id + '/extra', '=1+1']) {
    expect(() => preissued.scannedPreissuedCardId(value)).toThrow('完整预制卡号')
  }
  expect(preissued.preissuedCardNumbers([{ cardId: id }, { cardId: secondId }])).toBe(
    `${id}\n${secondId}\n`,
  )
})
