import { readFileSync } from 'node:fs'
import { ModuleKind, transpileModule } from 'typescript'
import { afterEach, expect, it, vi } from 'vitest'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import type { ImportBatch, ImportEntry, ImportFormat } from './import-api'
import { formatFieldValue } from './power'
import { requestFailure, type RequestFailure } from './request-failure'
import { useListExpansion } from './use-list-expansion'
import { useScopedRequest } from './use-scoped-request'

const filename = 'QsoImportPanel.vue'
const source = readFileSync(new URL(`./components/${filename}`, import.meta.url), 'utf8')
const script = compileScript(parse(source, { filename }).descriptor, { id: filename })
const compiled = transpileModule(script.content, {
  compilerOptions: { module: ModuleKind.CommonJS },
}).outputText

type ProgressRow = Pick<ImportEntry, 'number' | 'state' | 'decisionPending'>

interface Panel {
  format: vue.Ref<ImportFormat>
  formats: { value: ImportFormat; label: string }[]
  sourceRowLabel: (entry: Pick<ImportEntry, 'mapping'>) => string
  rowFacts: (mapping: { fields: Record<string, string> }) => { label: string; value: string }[]
  confirmImport: () => Promise<void>
  canConfirm: vue.ComputedRef<boolean>
  batch: vue.ComputedRef<ImportBatch | undefined>
  entries: vue.ComputedRef<{ items: ProgressRow[] } | undefined>
  failure: vue.ComputedRef<RequestFailure | undefined>
  refresh: () => Promise<void>
  canReviewEntry: (entry: ProgressRow) => boolean
}

function batch(state: string, imported = 0, id = 'batch-a') {
  return {
    id,
    state,
    format: 'ADI',
    counts: { READY: 34 - imported, IMPORTED: imported },
  } satisfies Partial<ImportBatch>
}

const pendingRow: ProgressRow = { number: 1, state: 'READY', decisionPending: true }
const finishedRow: ProgressRow = { number: 1, state: 'IMPORTED', decisionPending: false }
const scopes: vue.EffectScope[] = []

afterEach(() => {
  scopes.splice(0).forEach((scope) => scope.stop())
  vi.useRealTimers()
})

async function openPanel(state = 'RUNNING', format: ImportBatch['format'] = 'ADI') {
  vi.useFakeTimers()
  const api = {
    get: vi.fn().mockResolvedValue({ ...batch(state), format, version: 1 }),
    preview: vi.fn().mockResolvedValue({
      items: [],
      total: 34,
      issues: [],
      missingIdentity: 0,
      sourceFieldNames: [],
    }),
    confirm: vi.fn().mockResolvedValue({}),
    entries: vi.fn().mockResolvedValue({ items: [pendingRow] }),
  }
  const emit = vi.fn()
  const props = vue.reactive({
    batchId: 'batch-a',
    instance: {
      callsignId: 'radio-a',
      defaultActivity: { activityId: 'default', name: '默认活动' },
      permissions: { p02Operate: true },
    },
  })
  const modules: Record<string, unknown> = {
    vue,
    '../api': { requestFailure },
    '../import-api': { importApi: api },
    '../use-scoped-request': { useScopedRequest },
    '../use-list-expansion': { useListExpansion },
    '../use-time-display': { useTimeDisplay: () => ({ timeZone: vue.ref('UTC') }) },
    '../time-display': {},
    '../qso-details': { qsoDetailFields: [] },
    '../power': { formatFieldValue },
    '@halo-dev/components': { Toast: { success: vi.fn() } },
  }
  const exports = {} as { default: { setup: (props: unknown, context: unknown) => Panel } }
  new Function('require', 'exports', compiled)((name: string) => {
    if (name.endsWith('.vue')) return { default: {} }
    if (!(name in modules)) throw new Error(`Unexpected import panel dependency: ${name}`)
    return modules[name]
  }, exports)
  const scope = vue.effectScope()
  scopes.push(scope)
  const panel = scope.run(() => exports.default.setup(props, { expose: () => {}, emit }))!
  await vi.advanceTimersByTimeAsync(0)
  return { panel, api, emit, props, scope }
}

it('后台任务完成后自动刷新统计和当前页，且停止读取', async () => {
  const { panel, api, emit } = await openPanel()
  api.get.mockResolvedValueOnce(batch('RUNNING'))
  api.get.mockResolvedValueOnce(batch('COMPLETED', 34))
  api.entries.mockResolvedValue({ items: [finishedRow] })

  await vi.advanceTimersByTimeAsync(3000)
  expect(api.get).toHaveBeenCalledTimes(2)
  expect(api.entries).toHaveBeenCalledTimes(1)
  expect(panel.canReviewEntry(pendingRow)).toBe(false)

  await vi.advanceTimersByTimeAsync(3000)
  expect(panel.batch.value?.state).toBe('COMPLETED')
  expect(panel.batch.value?.counts.IMPORTED).toBe(34)
  expect(panel.entries.value?.items).toEqual([finishedRow])
  expect(emit).toHaveBeenCalledWith('import-completed')

  await vi.advanceTimersByTimeAsync(9000)
  expect(api.get).toHaveBeenCalledTimes(3)
  expect(api.entries).toHaveBeenCalledTimes(2)
})

it('暂停后显示可继续的条目，停止自动查询', async () => {
  const { panel, api } = await openPanel()
  api.get.mockResolvedValueOnce(batch('PAUSED'))

  await vi.advanceTimersByTimeAsync(3000)

  expect(panel.batch.value?.state).toBe('PAUSED')
  expect(panel.canReviewEntry(pendingRow)).toBe(true)
  await vi.advanceTimersByTimeAsync(9000)
  expect(api.get).toHaveBeenCalledTimes(2)
})

it('切换批次后忽略较晚返回的旧批次完成状态', async () => {
  const { panel, api, emit, props, scope } = await openPanel()
  let finish!: (value: ReturnType<typeof batch>) => void
  api.get.mockReturnValueOnce(
    new Promise<ReturnType<typeof batch>>((resolve) => (finish = resolve)),
  )
  await vi.advanceTimersByTimeAsync(3000)
  api.get.mockResolvedValue(batch('PAUSED', 0, 'batch-b'))
  props.batchId = 'batch-b'
  await vi.advanceTimersByTimeAsync(0)
  finish(batch('COMPLETED', 34))
  await vi.advanceTimersByTimeAsync(0)

  expect(panel.batch.value?.id).toBe('batch-b')
  expect(emit).not.toHaveBeenCalledWith('import-completed')
  scope.stop()
  await vi.advanceTimersByTimeAsync(9000)
  expect(api.get).toHaveBeenCalledTimes(3)
})

it('刷新失败时保留最近的结果，手工重读后恢复状态', async () => {
  const { panel, api } = await openPanel()
  api.get.mockRejectedValueOnce(new Error('测试网络失败'))

  await vi.advanceTimersByTimeAsync(3000)
  expect(panel.failure.value?.message).toBe('测试网络失败')
  expect(panel.entries.value?.items).toEqual([pendingRow])
  expect(panel.canReviewEntry(pendingRow)).toBe(false)

  api.get.mockResolvedValueOnce(batch('COMPLETED', 34))
  api.entries.mockResolvedValueOnce({ items: [finishedRow] })
  await panel.refresh()
  expect(panel.failure.value).toBeUndefined()
  expect(panel.entries.value?.items).toEqual([finishedRow])
})

it.each(['CABRILLO_RST', 'CABRILLO_GRID'] as const)(
  'Cabrillo 批次按固定布局 %s 预览和确认',
  async (format) => {
    const { panel, api } = await openPanel('DRAFT', format)
    expect(panel.format.value).toBe(format)
    expect(api.preview).toHaveBeenCalledWith('radio-a', 'batch-a', format, 1, 20)
    expect(panel.canConfirm.value).toBe(true)

    await panel.confirmImport()
    expect(api.confirm).toHaveBeenCalledWith(
      'radio-a',
      'batch-a',
      expect.objectContaining({ format, version: 1, activityId: 'default' }),
    )
  },
)

it('结构化导入仅展示已提交的结果，保留文档中实际行号，不开放文件上传或再次确认', async () => {
  const { panel, api } = await openPanel('COMPLETED', 'STRUCTURED')
  expect(panel.formats.map(({ value }) => value)).not.toContain('STRUCTURED')
  expect(api.preview).not.toHaveBeenCalled()
  expect(api.entries).toHaveBeenCalledWith('radio-a', 'batch-a', 1, 20)
  expect(
    panel.sourceRowLabel({
      mapping: {
        fields: null,
        issues: [],
        missing: [],
        definitions: [],
        sourceFields: [
          { name: '工作表', value: 'Sheet1 (2)', type: null, attributes: {} },
          { name: '原始序号', value: '22', type: null, attributes: {} },
          { name: '原始行号', value: '27', type: null, attributes: {} },
        ],
      },
    }),
  ).toBe('Sheet1 (2) · 第 27 行')
  await panel.confirmImport()
  expect(api.confirm).not.toHaveBeenCalled()
})

it('导入预览按实际功率单位区分档位和瓦数', async () => {
  const { panel } = await openPanel('DRAFT')
  expect(panel.rowFacts({ fields: { txPwr: 'H', rxPwr: '2.5' } })).toEqual([
    { label: '我方功率', value: 'H 档' },
    { label: '对方功率', value: '2.5 W' },
  ])
})
