import { readFileSync } from 'node:fs'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import { ModuleKind, transpileModule } from 'typescript'
import { afterEach, expect, it, vi } from 'vitest'
import type {
  MigrationDetail,
  MigrationJob,
  MigrationLinkChoice,
  MigrationOverview,
} from './migration-api'
import * as selection from './migration-selection'
import * as stock from './stock-form'
import * as failure from './request-failure'

const filename = 'V2Migration.vue'
const source = readFileSync(new URL(`./views/${filename}`, import.meta.url), 'utf8')
const script = compileScript(parse(source, { filename }).descriptor, { id: filename })
const compiled = transpileModule(script.content, {
  compilerOptions: { module: ModuleKind.CommonJS },
}).outputText

interface PageSetup {
  load(): Promise<void>
  openJob(id: string): Promise<void>
  readDetail(id: string): Promise<void>
  refresh(): Promise<void>
  startPreview(): Promise<void>
  confirmMigration(): void
  continueMigration(): Promise<void>
  overview: vue.Ref<MigrationOverview | undefined>
  detail: vue.Ref<MigrationDetail | undefined>
  callsign: vue.Ref<string>
  qsoCallsign: vue.Ref<string>
  fillQsoCallsign: vue.Ref<boolean>
  serverTimeZone: vue.Ref<string>
  confirmSnapshots: vue.Ref<boolean>
  confirmIgnored: vue.Ref<boolean>
  canConfirm: vue.Ref<boolean>
  uncertain: vue.Ref<boolean>
  dirty: vue.Ref<boolean>
  reading: vue.Ref<boolean>
  actionError: vue.Ref<string>
  choices: vue.Ref<Record<string, MigrationLinkChoice>>
  checkedIds: vue.Ref<string[]>
}

function fixture(state: MigrationJob['state'] = 'READY'): MigrationDetail {
  return {
    job: {
      id: 'migration-1',
      version: 3,
      state,
      actor: 'superuser',
      createdAt: '2026-11-15T10:00:00Z',
      reason: null,
      completed: 0,
      total: 12,
      callsignId: null,
    },
    preview:
      state === 'PREVIEWING'
        ? null
        : {
            browserTimeZone: 'Asia/Tokyo',
            serverTimeZone: 'Asia/Shanghai',
            sourceCounts: {},
            stationProfiles: [{ sourceId: 'station', sourceCallsign: 'BI1ABC' }],
            counts: {
              sourceQsoRecords: 1,
              sourceCardRecords: 3,
              physicalCards: 3,
              ignoredCardRecords: 0,
              nonPhysicalCardRecords: 0,
              classificationComplete: true,
            },
            designRows: [
              {
                sourceId: 'design',
                cardVersion: '2026',
                sortOrder: 1,
                usages: { qsl: true, eyeballOnline: true, eyeballOffline: false },
                sourceBase: 3,
                occupiedCards: 3,
                reservedCards: 0,
                stock: {
                  sourceBase: 3,
                  occupiedCards: 3,
                  reservedCards: 0,
                  blankCards: 0,
                  targetTotal: 3,
                  availableCards: 0,
                  problem: null,
                  basis: 'SOURCE_TOTAL',
                },
              },
            ],
            physicalCards: [],
            receivedLinks: [
              {
                sourceReceivedId: 'received',
                candidates: ['one', 'two'].map((id) => ({
                  previewKey: id,
                  sourceCardId: id,
                  cardVersion: '2026',
                  sourceDesignId: 'design',
                })),
                nonPhysicalReferences: [],
                initialChoice: null,
                pendingReason: 'CHOICE_REQUIRED',
                issues: [],
              },
            ],
            issues: [],
          },
    receivedInfo: { received: { number: 'R001', call: 'JA1XYZ', receivedDate: '2026-01-01' } },
    cardInfo: {},
  }
}

const scopes: vue.EffectScope[] = []
afterEach(() => {
  scopes.splice(0).forEach((scope) => scope.stop())
  vi.useRealTimers()
})

async function openPage(initial = fixture()) {
  const current = { value: initial }
  const api = {
    list: vi
      .fn()
      .mockImplementation(async () => ({ maintaining: true, jobs: [current.value.job] })),
    get: vi.fn().mockImplementation(async () => structuredClone(current.value)),
    preview: vi.fn().mockResolvedValue(initial.job),
    confirm: vi.fn().mockImplementation(async () => {
      current.value = {
        ...current.value,
        job: { ...current.value.job, version: 4, state: 'RUNNING' },
      }
      return current.value.job
    }),
    continue: vi.fn().mockResolvedValue({ ...initial.job, state: 'RUNNING' }),
  }
  let confirmation: (() => Promise<void>) | undefined
  const mounted: (() => void)[] = []
  const unmounted: (() => void)[] = []
  const dialog = {
    warning: vi.fn((input: { onConfirm: () => Promise<void> }) => {
      confirmation = input.onConfirm
    }),
  }
  const modules: Record<string, unknown> = {
    vue: {
      ...vue,
      onMounted: (callback: () => void) => mounted.push(callback),
      onUnmounted: (callback: () => void) => unmounted.push(callback),
    },
    '@halo-dev/components': { Dialog: dialog },
    '../migration-api': { migrationApi: api },
    '../migration-time': { captureMigrationTimeContext: () => ({ browserTimeZone: 'Asia/Tokyo' }) },
    '../migration-selection': selection,
    '../card-design-usages': {},
    '../stock-form': stock,
    '../request-failure': failure,
    '../time-display': {},
    '../use-time-display': { useTimeDisplay: () => ({ timeZone: vue.ref('UTC') }) },
    '../use-unsaved-form': { useUnsavedForm: () => {} },
  }
  const exports = {} as { default: { setup: (props: unknown, context: unknown) => PageSetup } }
  new Function('require', 'exports', compiled)((name: string) => {
    if (name.endsWith('.vue')) return { default: {} }
    if (!(name in modules)) throw new Error(`Unexpected dependency: ${name}`)
    return modules[name]
  }, exports)
  const scope = vue.effectScope()
  scopes.push(scope)
  const page = scope.run(() => exports.default.setup({}, { expose: () => {} }))!
  await page.load()
  await page.openJob(initial.job.id)
  return {
    page,
    api,
    current,
    dialog,
    confirm: () => confirmation?.(),
    mount: () => mounted.forEach((run) => run()),
    unmount: () => unmounted.forEach((run) => run()),
  }
}

function review(page: PageSetup) {
  page.choices.value = { received: { cardId: null } }
  page.confirmSnapshots.value = true
  page.confirmIgnored.value = true
}

it('打开核对不自动选择多候选、不勾选补齐；明确不关联及两项确认后才可开始', async () => {
  const { page, api, dialog, confirm } = await openPage()
  expect(page.callsign.value).toBe('BI1ABC')
  expect(page.fillQsoCallsign.value).toBe(false)
  expect(page.checkedIds.value).toEqual([])
  expect(page.choices.value).toEqual({})
  page.confirmSnapshots.value = true
  page.confirmIgnored.value = true
  expect(page.canConfirm.value).toBe(false)
  page.choices.value = { received: { cardId: null } }
  expect(page.canConfirm.value).toBe(true)
  page.confirmMigration()
  expect(api.confirm).not.toHaveBeenCalled()
  expect(dialog.warning).toHaveBeenCalledWith(expect.objectContaining({ confirmType: 'primary' }))
  await confirm()
  expect(api.confirm).toHaveBeenCalledWith(
    'migration-1',
    expect.objectContaining({
      version: 3,
      callsign: 'BI1ABC',
      confirmedQsoStationCallsign: null,
      receivedLinks: { received: { cardId: null } },
      confirmSnapshots: true,
    }),
  )
  expect(page.detail.value?.job.state).toBe('RUNNING')
  expect(page.dirty.value).toBe(false)
})

it('明确勾选补齐才发送人工核对的完整呼号；空白盘点不误传0', async () => {
  const { page, api, confirm } = await openPage()
  review(page)
  page.fillQsoCallsign.value = true
  page.qsoCallsign.value = 'BI1ABC/P'
  page.confirmMigration()
  await confirm()
  expect(api.confirm.mock.calls[0][1]).toMatchObject({
    confirmedQsoStationCallsign: 'BI1ABC/P',
    designs: { design: { countedBlankCards: null, order: 1 } },
  })
})

it('提交响应未知保留手选并阻止重复提交，成功回读后按实际状态继续', async () => {
  const { page, api, confirm, current } = await openPage()
  review(page)
  api.confirm.mockRejectedValueOnce(new Error('connection lost'))
  page.confirmMigration()
  await confirm()
  expect(page.uncertain.value).toBe(true)
  expect(page.canConfirm.value).toBe(false)
  expect(page.choices.value).toEqual({ received: { cardId: null } })
  expect(page.actionError.value).toContain('重新读取任务')
  current.value.job.state = 'RUNNING'
  await page.refresh()
  expect(page.uncertain.value).toBe(false)
  expect(page.detail.value?.job.state).toBe('RUNNING')
  expect(api.confirm).toHaveBeenCalledTimes(1)
})

it('读取遭撤权即清空原件私人信息与选择，不保留旧详情或卡死读取状态', async () => {
  const { page, api } = await openPage()
  review(page)
  api.get.mockRejectedValueOnce({ isAxiosError: true, response: { status: 403, data: {} } })
  await page.readDetail('migration-1')
  expect(page.detail.value).toBeUndefined()
  expect(page.overview.value).toBeUndefined()
  expect(page.choices.value).toEqual({})
  expect(page.callsign.value).toBe('')
  expect(page.reading.value).toBe(false)
  expect(page.actionError.value).toContain('超级管理员')
})

it('轮询读取后台预览结果，暂停后不自动继续，离页后停止轮询', async () => {
  vi.useFakeTimers()
  const { page, api, current, mount, unmount } = await openPage(fixture('PREVIEWING'))
  mount()
  await vi.advanceTimersByTimeAsync(1)
  current.value = fixture()
  await vi.advanceTimersByTimeAsync(3000)
  expect(page.detail.value?.job.state).toBe('READY')
  expect(page.callsign.value).toBe('BI1ABC')
  current.value = fixture('PAUSED')
  await page.refresh()
  await vi.advanceTimersByTimeAsync(6000)
  expect(api.continue).not.toHaveBeenCalled()
  unmount()
  const reads = api.get.mock.calls.length
  await vi.advanceTimersByTimeAsync(6000)
  expect(api.get).toHaveBeenCalledTimes(reads)
})

it('旧服务器时区没有默认值；创建预览明确捕获浏览器时区', async () => {
  const { page, api } = await openPage()
  page.overview.value = { maintaining: false, jobs: [] }
  expect(page.serverTimeZone.value).toBe('')
  await page.startPreview()
  expect(api.preview).not.toHaveBeenCalled()
  page.serverTimeZone.value = 'Asia/Shanghai'
  await page.startPreview()
  expect(api.preview).toHaveBeenCalledWith({
    serverTimeZone: 'Asia/Shanghai',
    browserTimeZone: 'Asia/Tokyo',
  })
})

it('READY可重新预览，但须确认放弃尚未提交的人工选择', async () => {
  const { page, api, confirm } = await openPage()
  if (!page.overview.value) throw new Error('Expected overview')
  page.overview.value.maintaining = false
  page.serverTimeZone.value = 'Asia/Shanghai'
  review(page)
  await page.startPreview()
  expect(api.preview).not.toHaveBeenCalled()
  await confirm()
  expect(api.preview).toHaveBeenCalledTimes(1)
})

it('旧源维护且没有迁移任务时允许首次预览，活动任务仍阻止重复创建', async () => {
  const { page, api } = await openPage()
  page.overview.value = { maintaining: true, jobs: [] }
  page.serverTimeZone.value = 'Asia/Shanghai'
  await page.startPreview()
  expect(api.preview).toHaveBeenCalledWith({
    serverTimeZone: 'Asia/Shanghai',
    browserTimeZone: 'Asia/Tokyo',
  })
  api.preview.mockClear()
  for (const state of ['PREVIEWING', 'RUNNING', 'PAUSED'] as const) {
    page.overview.value = { maintaining: true, jobs: [fixture(state).job] }
    await page.startPreview()
    expect(api.preview).not.toHaveBeenCalled()
  }
})

it('真实JSON省略空字段时多候选仍须人工决定，明确不关联才允许提交', async () => {
  const wire: MigrationDetail = JSON.parse(
    JSON.stringify(fixture(), (_key, value) => (value === null ? undefined : value)),
  )
  const { page, api, dialog, confirm } = await openPage(wire)
  page.confirmSnapshots.value = true
  page.confirmIgnored.value = true
  expect(page.canConfirm.value).toBe(false)
  page.confirmMigration()
  expect(dialog.warning).not.toHaveBeenCalled()
  expect(api.confirm).not.toHaveBeenCalled()
  page.choices.value = { received: { cardId: null } }
  expect(page.canConfirm.value).toBe(true)
  page.confirmMigration()
  await confirm()
  expect(api.confirm).toHaveBeenCalledWith(
    'migration-1',
    expect.objectContaining({
      receivedLinks: { received: { cardId: null } },
    }),
  )
})
