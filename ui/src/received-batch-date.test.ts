import { readFileSync } from 'node:fs'
import { ModuleKind, ScriptTarget, transpileModule } from 'typescript'
import { beforeEach, expect, it, vi } from 'vitest'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import { axiosInstance } from '@halo-dev/api-client'
import type { CallsignInstance } from './api'
import { receivedApi, type ReceivedSummary } from './received-api'
import * as receivedForm from './received-form'
import * as receivedNavigation from './received-navigation'
import { writeFailure } from './request-failure'
import * as tableOrder from './table-order'

vi.mock('@halo-dev/api-client', () => ({ axiosInstance: { post: vi.fn() } }))

const instance = () =>
  vue.reactive({
    callsignId: 'station/a',
    blocked: false,
    permissions: { p03Operate: true, p03Manage: true, readAudit: false },
  }) as CallsignInstance
const record = (id: string, changes: Partial<ReceivedSummary> = {}): ReceivedSummary => ({
  id,
  callsignId: 'station/a',
  version: 7,
  sequence: 1,
  number: `R-${id}`,
  kind: 'QSL',
  call: 'JA1ABC/P',
  receivedDate: '2026-12-01',
  name: null,
  createdBy: 'admin',
  createdAt: null,
  updatedBy: null,
  updatedAt: null,
  softDeleted: false,
  auditPending: false,
  imageCount: 0,
  source: 'QSO',
  ...changes,
})
const error = (status?: number) => ({
  isAxiosError: true,
  ...(status ? { response: { status, data: { message: `请求 ${status}` } } } : {}),
})

function setup<T>(
  file: string,
  props: object,
  dependencies: Record<string, unknown>,
  emit = vi.fn(),
) {
  const source = readFileSync(new URL(`./${file}.vue`, import.meta.url), 'utf8')
  const script = compileScript(parse(source, { filename: file }).descriptor, { id: file })
  const compiled = transpileModule(script.content, {
    compilerOptions: { module: ModuleKind.CommonJS, target: ScriptTarget.ES2022 },
  }).outputText
  const exports = {} as { default: { setup: (props: object, context: object) => T } }
  new Function('require', 'exports', compiled)((name: string) => {
    if (name in dependencies) return dependencies[name]
    if (name === 'vue') return vue
    if (name === '@halo-dev/components') return {}
    if (name.endsWith('.vue')) return { default: {} }
    throw new Error(`Unexpected dependency ${name}`)
  }, exports)
  return { page: exports.default.setup(props, { emit, expose() {} }), emit }
}

interface Dialog {
  receivedDate: vue.Ref<string>
  finished: vue.Ref<boolean>
  results: vue.Ref<Array<{ id: string; state: string; message: string }>>
  changeDate: () => Promise<void>
}
function dialog(records: ReceivedSummary[]) {
  const changeDate = vi.fn()
  const currentInstance = instance()
  let unmount = () => {}
  const value = setup<Dialog>(
    'components/ReceivedBatchDateDialog',
    { instance: currentInstance, records },
    {
      vue: { ...vue, onUnmounted: (callback: () => void) => (unmount = callback) },
      '../received-api': { receivedApi: { changeDate } },
      '../received-form': receivedForm,
      '../request-failure': { writeFailure },
    },
  )
  return { ...value, currentInstance, changeDate, unmount: () => unmount() }
}

beforeEach(() => vi.mocked(axiosInstance.post).mockReset())

it('收到日期窄命令只发送勾选时版本和真实日期，保留实例及记录路径编码', async () => {
  const updated = record('item/a')
  vi.mocked(axiosInstance.post).mockResolvedValue({ data: updated })
  await expect(
    receivedApi.changeDate('station/a', 'item/a', { version: 7, receivedDate: '2024-02-29' }),
  ).resolves.toBe(updated)
  expect(axiosInstance.post).toHaveBeenCalledExactlyOnceWith(
    '/apis/console.api.qsl.halo.run/v1alpha1/instances/station%2Fa/received-items/item%2Fa/received-date',
    { version: 7, receivedDate: '2024-02-29' },
  )
})

it('不默认或清空日期；逐项继续校验、缺失与版本冲突，并区分已改和未变化', async () => {
  const records = [
    record('changed'),
    record('same', { receivedDate: '2024-02-29', kind: 'OTHER', call: null }),
    record('incomplete', { call: null }),
    record('gone'),
    record('conflict'),
    record('last', { kind: 'EYEBALL' }),
  ]
  const { page, changeDate, emit } = dialog(records)
  expect(page.receivedDate.value).toBe('')
  for (const date of ['', '2025-02-29', '2026-13-01']) {
    page.receivedDate.value = date
    await page.changeDate()
  }
  expect(changeDate).not.toHaveBeenCalled()
  changeDate
    .mockResolvedValueOnce(records[0])
    .mockResolvedValueOnce(records[1])
    .mockRejectedValueOnce(error(400))
    .mockRejectedValueOnce(error(404))
    .mockRejectedValueOnce(error(409))
    .mockResolvedValueOnce(records[5])
  page.receivedDate.value = '2024-02-29'
  await page.changeDate()
  expect(changeDate).toHaveBeenCalledTimes(6)
  expect(changeDate).toHaveBeenNthCalledWith(6, 'station/a', 'last', {
    version: 7,
    receivedDate: '2024-02-29',
  })
  expect(page.results.value.map((result) => result.state)).toEqual([
    'CHANGED',
    'UNCHANGED',
    'FAILED',
    'FAILED',
    'FAILED',
    'CHANGED',
  ])
  expect(page.results.value[2].message).toContain('前往详情补齐对方完整呼号')
  expect(emit).toHaveBeenCalledWith('completed', ['changed', 'same', 'last'])
  await page.changeDate()
  expect(changeDate).toHaveBeenCalledTimes(6)
})

it.each([401, 403, 503, undefined])(
  '遇到 %s 时停止后续提交并保留完整结果，不自动重发',
  async (status) => {
    const { page, changeDate, emit } = dialog([record('done'), record('failed'), record('waiting')])
    page.receivedDate.value = '2026-12-06'
    changeDate.mockResolvedValueOnce(record('done')).mockRejectedValueOnce(error(status))
    await page.changeDate()
    expect(changeDate).toHaveBeenCalledTimes(2)
    expect(page.results.value.map((result) => result.state)).toEqual([
      'CHANGED',
      status === undefined || status >= 500 ? 'UNKNOWN' : 'FAILED',
      'UNPROCESSED',
    ])
    if (status === undefined || status >= 500)
      expect(page.results.value[1].message).toContain('保存结果尚未确认')
    expect(emit.mock.calls).toEqual([['completed', ['done']]])
    await page.changeDate()
    expect(changeDate).toHaveBeenCalledTimes(2)
  },
)

it('已保存但审计待补记时保留已改结果并停止后续提交', async () => {
  const { page, changeDate, emit } = dialog([record('pending-audit'), record('waiting')])
  page.receivedDate.value = '2026-12-06'
  changeDate.mockResolvedValueOnce(record('pending-audit', { auditPending: true }))
  await page.changeDate()
  expect(changeDate).toHaveBeenCalledTimes(1)
  expect(page.results.value.map((result) => result.state)).toEqual(['CHANGED', 'UNPROCESSED'])
  expect(page.results.value[0].message).toContain('审计待补记')
  expect(emit).toHaveBeenCalledWith('completed', ['pending-audit'])
})

it.each(['unmount', 'instance', 'permission', 'blocked'])(
  '提交串行且重复点击无效；%s 变化后不再提交下一条',
  async (change) => {
    const { page, changeDate, emit, unmount, currentInstance } = dialog([
      record('first'),
      record('second'),
    ])
    let finish!: (value: ReceivedSummary) => void
    changeDate.mockImplementation(
      () => new Promise<ReceivedSummary>((resolve) => (finish = resolve)),
    )
    page.receivedDate.value = '2026-12-06'
    const pending = page.changeDate()
    await page.changeDate()
    expect(changeDate).toHaveBeenCalledTimes(1)
    if (change === 'unmount') unmount()
    if (change === 'instance') currentInstance.callsignId = 'station/b'
    if (change === 'permission') currentInstance.permissions.p03Operate = false
    if (change === 'blocked') currentInstance.blocked = true
    finish(record('first'))
    await pending
    expect(changeDate).toHaveBeenCalledTimes(1)
    if (change === 'unmount' || change === 'instance') expect(emit).not.toHaveBeenCalled()
    else expect(emit).toHaveBeenCalledWith('completed', ['first'])
  },
)

it('跨页选择保留旧版本；切换筛选、实例或已删除视图清空，结果关闭后才刷新', async () => {
  const currentInstance = instance()
  const route = vue.reactive({ query: {} as Record<string, string>, fullPath: '/received' })
  const data = vue.shallowRef({ items: [record('first')], size: 20, total: 2 })
  const run = vi.fn()
  const scope = vue.effectScope()
  interface List {
    selected: Map<string, ReceivedSummary>
    dateTargets: vue.Ref<ReceivedSummary[] | undefined>
    canChangeDate: vue.Ref<boolean>
    selectItem: (record: ReceivedSummary, checked: boolean) => void
    selectPage: (checked: boolean) => void
    openBatchDate: () => void
    acceptBatchResult: (ids: string[]) => void
    closeBatchDate: () => void
  }
  const page = scope.run(
    () =>
      setup<List>(
        'views/ReceivedItems',
        { instance: currentInstance },
        {
          'vue-router': { useRoute: () => route, useRouter: () => ({ push: vi.fn() }) },
          '../received-api': { receivedApi: { list: vi.fn() } },
          '../received-form': receivedForm,
          '../received-navigation': receivedNavigation,
          '../table-order': tableOrder,
          '../use-scoped-request': {
            useScopedRequest: () => ({ data, run, loading: vue.ref(false), failure: vue.ref() }),
          },
        },
      ).page,
  )!
  try {
    page.selectPage(true)
    route.query.page = '2'
    data.value = { items: [record('second')], size: 20, total: 2 }
    await vue.nextTick()
    page.selectPage(true)
    page.selectItem(record('first', { version: 99 }), true)
    expect([...page.selected.keys()]).toEqual(['first', 'second'])
    expect(page.selected.get('first')?.version).toBe(7)
    page.openBatchDate()
    const before = run.mock.calls.length
    page.acceptBatchResult(['first'])
    expect([...page.selected.keys()]).toEqual(['second'])
    expect(page.dateTargets.value).toHaveLength(2)
    expect(run).toHaveBeenCalledTimes(before)
    page.closeBatchDate()
    expect(run).toHaveBeenCalledTimes(before + 1)
    route.query.kind = 'OTHER'
    await vue.nextTick()
    expect(page.selected.size).toBe(0)
    page.selectItem(record('second'), true)
    currentInstance.callsignId = 'station/b'
    await vue.nextTick()
    expect(page.selected.size).toBe(0)
    page.selectItem(record('second'), true)
    route.query.deleted = 'true'
    await vue.nextTick()
    expect(page.selected.size).toBe(0)
    expect(page.canChangeDate.value).toBe(false)
    page.selectItem(record('third'), true)
    expect(page.selected.size).toBe(0)
  } finally {
    scope.stop()
  }
})
