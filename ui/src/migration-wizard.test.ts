import { readFileSync } from 'node:fs'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import { ModuleKind, transpileModule } from 'typescript'
import { afterEach, expect, it, vi } from 'vitest'
import type {
  MigrationDetail,
  MigrationDraftValues,
  MigrationReviewStep,
  MigrationJob,
  MigrationLinkChoice,
  MigrationOverview,
} from './migration-api'
import * as selection from './migration-selection'
import * as tableOrder from './table-order'
import * as stock from './stock-form'
import * as failure from './request-failure'
import * as progress from './migration-progress'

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
  nextStep(): Promise<void>
  goToStep(index: number): Promise<void>
  saveStep(step: MigrationReviewStep): Promise<boolean>
  canOpenStep(index: number): boolean
  reloadSavedDraft(): void
  stepIndex: vue.Ref<number>
  completedSteps: vue.Ref<MigrationReviewStep[]>
  designs: vue.Ref<
    {
      sourceId: string
      usages: { qsl: boolean; eyeballOnline: boolean; eyeballOffline: boolean }
      order: string
      countedBlankCards: string
    }[]
  >
  overview: vue.Ref<MigrationOverview | undefined>
  detail: vue.Ref<MigrationDetail | undefined>
  callsign: vue.Ref<string>
  qsoCallsign: vue.Ref<string>
  fillQsoCallsign: vue.Ref<boolean>
  confirmedQsoCallsign: vue.Ref<string | null>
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
  phase: vue.Ref<string>
  writeEstimate: vue.Ref<string>
  showWriteCount: vue.Ref<boolean>
}

function fixture(
  state: MigrationJob['state'] = 'READY',
  sourceCallsign: string | null = 'BI1ABC',
): MigrationDetail {
  return {
    job: {
      id: 'migration-1',
      version: 3,
      state,
      stage: state === 'RUNNING' || state === 'PAUSED' ? 'WRITE' : 'REVIEW',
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
            stationProfiles: [{ sourceId: 'station', sourceCallsign }],
            sourceQsoCallsign: sourceCallsign,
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
  vi.restoreAllMocks()
})

const reviewSteps: MigrationReviewStep[] = ['SCOPE', 'TARGET', 'DESIGNS', 'LINKS', 'FINAL']
type DraftInput = { version: number; step: MigrationReviewStep; values: MigrationDraftValues }

function savedReply(
  detail: MigrationDetail,
  input: DraftInput,
  confirmedSteps = [...new Set([...(detail.draft?.confirmedSteps ?? []), input.step])],
  nextStep = reviewSteps.find((step) => !confirmedSteps.includes(step)) ?? 'FINAL',
): MigrationDetail {
  return JSON.parse(
    JSON.stringify({
      ...detail,
      job: { ...detail.job, version: detail.job.version + 1 },
      draft: {
        values: { ...detail.draft?.values, ...input.values },
        confirmedSteps,
        nextStep,
      },
    }),
  )
}

function reviewedFixture() {
  const value = fixture()
  value.draft = {
    values: {
      confirmIgnored: true,
      callsign: 'BI1ABC',
      confirmedQsoStationCallsign: null,
      designs: {
        design: {
          usages: { qsl: true, eyeballOnline: true, eyeballOffline: false },
          order: 1,
          countedBlankCards: null,
        },
      },
      receivedLinks: { received: { cardId: 'one' } },
      confirmSnapshots: false,
    },
    confirmedSteps: ['SCOPE', 'TARGET', 'DESIGNS', 'LINKS'],
    nextStep: 'FINAL',
  }
  return value
}

async function openPage(initial = fixture(), openExisting = true) {
  const current = { value: initial }
  const api = {
    list: vi.fn().mockImplementation(async () => ({
      maintaining: true,
      jobs: [structuredClone(current.value.job)],
      timeZoneIds: ['UTC', 'Asia/Shanghai'],
    })),
    get: vi.fn().mockImplementation(async () => structuredClone(current.value)),
    preview: vi.fn().mockResolvedValue(initial.job),
    // Persist the response for a later read. Dependency invalidation is supplied explicitly
    // in the relevant cases; it is a server rule, not duplicated in this browser mock.
    saveDraft: vi.fn().mockImplementation(async (_id: string, input: DraftInput) => {
      current.value = savedReply(current.value, input)
      return structuredClone(current.value)
    }),
    confirm: vi.fn().mockImplementation(async () => {
      current.value = {
        ...current.value,
        job: { ...current.value.job, version: current.value.job.version + 1, state: 'RUNNING' },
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
    '../migration-progress': progress,
    '../migration-selection': selection,
    '../table-order': tableOrder,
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
  if (openExisting) await page.openJob(initial.job.id)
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

async function review(page: PageSetup) {
  page.confirmIgnored.value = true
  await page.nextStep()
  await page.nextStep()
  await page.nextStep()
  page.choices.value = { received: { cardId: null } }
  await page.nextStep()
  page.confirmSnapshots.value = true
}

it('新入口从说明页进入准备，不提前读取旧数据或写入业务', async () => {
  const { page, api } = await openPage(fixture(), false)
  expect(page.stepIndex.value).toBe(0)
  await page.nextStep()
  expect(page.stepIndex.value).toBe(1)
  expect(api.preview).not.toHaveBeenCalled()
  expect(api.saveDraft).not.toHaveBeenCalled()
  expect(api.confirm).not.toHaveBeenCalled()
})

it('旧READY预览从范围核对开始，不自动选择多候选或确认后续步骤', async () => {
  const { page, api } = await openPage()
  expect(page.stepIndex.value).toBe(2)
  expect(page.callsign.value).toBe('BI1ABC')
  expect(page.confirmedQsoCallsign.value).toBe('BI1ABC')
  expect(page.checkedIds.value).toEqual([])
  expect(page.choices.value).toEqual({})
  expect(page.completedSteps.value).toEqual([])
  expect(page.canOpenStep(2)).toBe(true)
  for (const index of [3, 4, 5, 6, 7]) expect(page.canOpenStep(index)).toBe(false)
  page.confirmSnapshots.value = true
  page.confirmIgnored.value = true
  page.choices.value = { received: { cardId: null } }
  page.confirmMigration()
  expect(page.canConfirm.value).toBe(false)
  expect(api.confirm).not.toHaveBeenCalled()
})

it('本步通过校验且草稿保存完成后才切页，正常下一步不创建业务', async () => {
  const { page, api, current } = await openPage()
  await page.nextStep()
  expect(api.saveDraft).not.toHaveBeenCalled()
  page.confirmIgnored.value = true
  let complete!: (value: MigrationDetail) => void
  api.saveDraft.mockImplementationOnce(() => new Promise((resolve) => (complete = resolve)))
  const saving = page.nextStep()
  expect(page.stepIndex.value).toBe(2)
  expect(page.canOpenStep(3)).toBe(false)
  const response = savedReply(current.value, {
    version: 3,
    step: 'SCOPE',
    values: { confirmIgnored: true },
  })
  complete(response)
  await saving
  expect(page.stepIndex.value).toBe(3)
  expect(page.dirty.value).toBe(false)
  expect(api.saveDraft).toHaveBeenCalledWith('migration-1', {
    version: 3,
    step: 'SCOPE',
    values: { confirmIgnored: true },
  })
  expect(api.confirm).not.toHaveBeenCalled()
})

it('逐步保存后最终确认再保存FINAL，并使用新的任务版本开始迁移', async () => {
  const { page, api, dialog, confirm } = await openPage()
  await review(page)
  expect(page.stepIndex.value).toBe(6)
  expect(api.saveDraft.mock.calls.map((call) => call[1].step)).toEqual([
    'SCOPE',
    'TARGET',
    'DESIGNS',
    'LINKS',
  ])
  expect(page.canConfirm.value).toBe(true)
  page.confirmMigration()
  expect(api.confirm).not.toHaveBeenCalled()
  expect(dialog.warning).toHaveBeenCalledWith(expect.objectContaining({ confirmType: 'primary' }))
  await confirm()
  expect(api.saveDraft.mock.lastCall?.[1]).toEqual({
    version: 7,
    step: 'FINAL',
    values: { confirmSnapshots: true },
  })
  expect(api.confirm).toHaveBeenCalledWith(
    'migration-1',
    expect.objectContaining({
      version: 8,
      callsign: 'BI1ABC',
      confirmedQsoStationCallsign: 'BI1ABC',
      receivedLinks: { received: { cardId: null } },
      confirmSnapshots: true,
    }),
  )
  expect(page.detail.value?.job.state).toBe('RUNNING')
  expect(page.stepIndex.value).toBe(7)
  expect(page.dirty.value).toBe(false)
})

it('旧站未提供可用主呼号时可填写人工已核实的完整呼号；空白盘点不误传0', async () => {
  const { page, api, confirm } = await openPage(fixture('READY', null))
  page.confirmIgnored.value = true
  await page.nextStep()
  page.callsign.value = 'BI1ABC'
  page.fillQsoCallsign.value = true
  page.qsoCallsign.value = 'BI1ABC/P'
  await page.nextStep()
  await page.nextStep()
  page.choices.value = { received: { cardId: null } }
  await page.nextStep()
  page.confirmSnapshots.value = true
  page.confirmMigration()
  await confirm()
  expect(api.confirm.mock.calls[0][1]).toMatchObject({
    confirmedQsoStationCallsign: 'BI1ABC/P',
    designs: { design: { countedBlankCards: null, order: 1 } },
  })
})

it('重新打开任务恢复已保存的值和进度，未保存的本页内容不会冒充草稿', async () => {
  const { page, current } = await openPage()
  page.confirmIgnored.value = true
  await page.nextStep()
  page.callsign.value = 'BI2ABC'
  await page.nextStep()
  page.designs.value[0].countedBlankCards = '8'
  const reopened = await openPage(structuredClone(current.value))
  expect(reopened.page.stepIndex.value).toBe(4)
  expect(reopened.page.callsign.value).toBe('BI2ABC')
  expect(reopened.page.confirmedQsoCallsign.value).toBe('BI1ABC')
  expect(reopened.page.designs.value[0].countedBlankCards).toBe('')
  expect(reopened.page.dirty.value).toBe(false)
  expect(page.dirty.value).toBe(true)
})

it('刷新同版本任务和返回上一步不覆盖尚未保存的核对输入', async () => {
  const { page, api } = await openPage(reviewedFixture())
  await page.goToStep(3)
  page.callsign.value = 'BI2ABC'
  await page.goToStep(2)
  await page.refresh()
  await page.goToStep(3)
  expect(page.callsign.value).toBe('BI2ABC')
  expect(page.stepIndex.value).toBe(3)
  expect(page.dirty.value).toBe(true)
  expect(api.saveDraft).not.toHaveBeenCalled()
})

it('草稿保存失败保持本页和输入，不自动继续或重复保存', async () => {
  const { page, api } = await openPage()
  page.confirmIgnored.value = true
  api.saveDraft.mockRejectedValueOnce(new Error('connection lost'))
  await page.nextStep()
  expect(page.stepIndex.value).toBe(2)
  expect(page.confirmIgnored.value).toBe(true)
  expect(page.dirty.value).toBe(true)
  expect(page.uncertain.value).toBe(true)
  expect(page.actionError.value).toContain('本步未完成保存确认')
  await page.nextStep()
  expect(api.saveDraft).toHaveBeenCalledTimes(1)
  expect(api.confirm).not.toHaveBeenCalled()
})

it('保存冲突回读后保留本地输入，明确载入服务端草稿才恢复办理', async () => {
  const { page, api, current, confirm } = await openPage(reviewedFixture())
  await page.goToStep(3)
  page.callsign.value = 'BI2LOCAL'
  api.saveDraft.mockRejectedValueOnce({ isAxiosError: true, response: { status: 409, data: {} } })
  await page.nextStep()
  current.value = savedReply(current.value, {
    version: 3,
    step: 'TARGET',
    values: { callsign: 'BI3REMOTE' },
  })
  await page.refresh()
  expect(page.callsign.value).toBe('BI2LOCAL')
  expect(page.uncertain.value).toBe(true)
  expect(page.actionError.value).toContain('其他页面更新')
  await page.refresh()
  expect(page.actionError.value).toContain('载入已保存草稿')
  await page.refresh()
  expect(page.actionError.value).toContain('载入已保存草稿')
  expect(page.detail.value?.job.state).toBe('READY')
  expect(page.uncertain.value).toBe(true)
  expect(page.callsign.value).toBe('BI2LOCAL')
  page.reloadSavedDraft()
  expect(page.callsign.value).toBe('BI2LOCAL')
  await confirm()
  expect(page.callsign.value).toBe('BI3REMOTE')
  expect(page.uncertain.value).toBe(false)
  expect(page.dirty.value).toBe(false)
  expect(page.stepIndex.value).toBe(6)
})

it('保存当前步骤只回填本步，其他步骤尚未保存的内容继续保留并阻止最终提交', async () => {
  const { page } = await openPage(reviewedFixture())
  await page.goToStep(3)
  page.callsign.value = 'BI2LOCAL'
  await page.goToStep(4)
  page.designs.value[0].countedBlankCards = '5'
  await page.nextStep()
  expect(page.stepIndex.value).toBe(6)
  expect(page.callsign.value).toBe('BI2LOCAL')
  expect(page.designs.value[0].countedBlankCards).toBe('5')
  expect(page.dirty.value).toBe(true)
  page.confirmSnapshots.value = true
  expect(page.canConfirm.value).toBe(false)
})

it('库存修改保留服务端认定的独立关联确认，直接回最终汇总', async () => {
  const { page, api, current } = await openPage(reviewedFixture())
  await page.goToStep(4)
  page.designs.value[0].countedBlankCards = '5'
  api.saveDraft.mockImplementationOnce(async (_id, input) => {
    current.value = savedReply(
      current.value,
      input,
      ['SCOPE', 'TARGET', 'DESIGNS', 'LINKS'],
      'FINAL',
    )
    current.value.reviewedStock = {
      design: {
        sourceBase: 3,
        occupiedCards: 3,
        reservedCards: 0,
        blankCards: 5,
        targetTotal: 8,
        availableCards: 5,
        problem: null,
        basis: 'COUNTED_BLANK_CARDS',
      },
    }
    return structuredClone(current.value)
  })
  await page.nextStep()
  expect(page.stepIndex.value).toBe(6)
  expect(page.completedSteps.value).toContain('LINKS')
  expect(page.choices.value).toEqual({ received: { cardId: 'one' } })
  expect(page.detail.value?.reviewedStock?.design.targetTotal).toBe(8)
  expect(page.confirmSnapshots.value).toBe(false)
})

it('顺序修改采用服务端失效结果返回关联页，保留原选择而不自动改绑', async () => {
  const { page, api, current } = await openPage(reviewedFixture())
  await page.goToStep(4)
  page.designs.value[0].order = '2'
  api.saveDraft.mockImplementationOnce(async (_id, input) => {
    current.value = savedReply(current.value, input, ['SCOPE', 'TARGET', 'DESIGNS'], 'LINKS')
    return structuredClone(current.value)
  })
  await page.nextStep()
  expect(page.stepIndex.value).toBe(5)
  expect(page.completedSteps.value).not.toContain('LINKS')
  expect(page.canOpenStep(6)).toBe(false)
  expect(page.choices.value).toEqual({ received: { cardId: 'one' } })
  await page.nextStep()
  expect(page.stepIndex.value).toBe(6)
  expect(api.saveDraft.mock.lastCall?.[1]).toMatchObject({
    step: 'LINKS',
    values: { receivedLinks: { received: { cardId: 'one' } } },
  })
})

it('FINAL保存失败不发起迁移，也不清除已选择的确认', async () => {
  const { page, api, confirm } = await openPage(reviewedFixture())
  page.confirmSnapshots.value = true
  api.saveDraft.mockRejectedValueOnce({
    isAxiosError: true,
    response: { status: 400, data: { message: '请重新核对' } },
  })
  page.confirmMigration()
  await confirm()
  expect(api.confirm).not.toHaveBeenCalled()
  expect(page.confirmSnapshots.value).toBe(true)
  expect(page.stepIndex.value).toBe(6)
})

it('迁移提交响应未知保留手选并阻止重复提交，回读实际运行状态后查看进度', async () => {
  const { page, api, confirm, current } = await openPage()
  await review(page)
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
  expect(page.stepIndex.value).toBe(7)
  expect(page.detail.value?.job.state).toBe('RUNNING')
  expect(api.confirm).toHaveBeenCalledTimes(1)
})

it('读取遭撤权即清空原件私人信息与选择，不保留旧详情或卡死读取状态', async () => {
  const { page, api } = await openPage()
  await review(page)
  api.get.mockRejectedValueOnce({ isAxiosError: true, response: { status: 403, data: {} } })
  await page.readDetail('migration-1')
  expect(page.detail.value).toBeUndefined()
  expect(page.overview.value).toBeUndefined()
  expect(page.choices.value).toEqual({})
  expect(page.callsign.value).toBe('')
  expect(page.reading.value).toBe(false)
  expect(page.actionError.value).toContain('超级管理员')
})

it('保存草稿遭撤权立即清除私人草稿，不继续下一步或执行', async () => {
  const { page, api } = await openPage(reviewedFixture())
  await page.goToStep(3)
  page.callsign.value = 'BI2ABC'
  api.saveDraft.mockRejectedValueOnce({ isAxiosError: true, response: { status: 403, data: {} } })
  await page.nextStep()
  expect(page.detail.value).toBeUndefined()
  expect(page.overview.value).toBeUndefined()
  expect(page.choices.value).toEqual({})
  expect(page.callsign.value).toBe('')
  expect(api.confirm).not.toHaveBeenCalled()
})

it('轮询读取后台预览结果，暂停后不自动继续，离页后停止轮询', async () => {
  vi.useFakeTimers()
  const { page, api, current, mount, unmount } = await openPage(fixture('PREVIEWING'))
  expect(page.stepIndex.value).toBe(1)
  mount()
  await vi.advanceTimersByTimeAsync(1)
  current.value = fixture()
  await vi.advanceTimersByTimeAsync(3000)
  expect(page.detail.value?.job.state).toBe('READY')
  expect(page.stepIndex.value).toBe(2)
  expect(page.callsign.value).toBe('BI1ABC')
  current.value = fixture('PAUSED')
  await page.refresh()
  expect(page.stepIndex.value).toBe(7)
  for (const index of [0, 1, 2, 3, 4, 5, 6]) expect(page.canOpenStep(index)).toBe(false)
  await vi.advanceTimersByTimeAsync(6000)
  expect(api.continue).not.toHaveBeenCalled()
  unmount()
  const reads = api.get.mock.calls.length
  await vi.advanceTimersByTimeAsync(6000)
  expect(api.get).toHaveBeenCalledTimes(reads)
})

it('完成任务仅显示结果，不能返回修改既定计划', async () => {
  const { page, api } = await openPage(fixture('COMPLETED'))
  expect(page.stepIndex.value).toBe(7)
  expect(page.canOpenStep(7)).toBe(true)
  expect(page.canOpenStep(4)).toBe(false)
  await page.saveStep('DESIGNS')
  page.confirmMigration()
  expect(api.saveDraft).not.toHaveBeenCalled()
  expect(api.confirm).not.toHaveBeenCalled()
})

it('旧服务器时区没有默认值；首次预览明确捕获浏览器时区', async () => {
  const { page, api } = await openPage(fixture(), false)
  page.overview.value = { maintaining: false, jobs: [], timeZoneIds: ['UTC', 'Asia/Shanghai'] }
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

it('READY重新预览始终确认边界，原草稿不传入新预览', async () => {
  const { page, api, confirm } = await openPage(reviewedFixture())
  await page.goToStep(1)
  page.serverTimeZone.value = 'UTC'
  await page.nextStep()
  expect(api.preview).not.toHaveBeenCalled()
  await confirm()
  expect(api.preview).toHaveBeenCalledWith({ serverTimeZone: 'UTC', browserTimeZone: 'Asia/Tokyo' })
  expect(api.saveDraft).not.toHaveBeenCalled()
})

it('旧源维护且没有迁移任务时允许首次预览，活动任务仍阻止重复创建', async () => {
  const { page, api } = await openPage(fixture(), false)
  page.overview.value = { maintaining: true, jobs: [], timeZoneIds: ['UTC', 'Asia/Shanghai'] }
  page.serverTimeZone.value = 'Asia/Shanghai'
  await page.startPreview()
  expect(api.preview).toHaveBeenCalledWith({
    serverTimeZone: 'Asia/Shanghai',
    browserTimeZone: 'Asia/Tokyo',
  })
  api.preview.mockClear()
  for (const state of ['PREVIEWING', 'RUNNING', 'PAUSED'] as const) {
    page.overview.value = {
      maintaining: true,
      jobs: [fixture(state).job],
      timeZoneIds: ['UTC', 'Asia/Shanghai'],
    }
    await page.startPreview()
    expect(api.preview).not.toHaveBeenCalled()
  }
})

it('真实JSON省略空字段时多候选仍须人工决定，明确不关联后保存才能推进', async () => {
  const wire: MigrationDetail = JSON.parse(
    JSON.stringify(fixture(), (_key, value) => (value === null ? undefined : value)),
  )
  const { page, api, dialog, confirm } = await openPage(wire)
  page.confirmIgnored.value = true
  await page.nextStep()
  await page.nextStep()
  await page.nextStep()
  expect(page.stepIndex.value).toBe(5)
  await page.nextStep()
  expect(page.stepIndex.value).toBe(5)
  expect(api.saveDraft).toHaveBeenCalledTimes(3)
  page.confirmMigration()
  expect(dialog.warning).not.toHaveBeenCalled()
  page.choices.value = { received: { cardId: null } }
  await page.nextStep()
  page.confirmSnapshots.value = true
  expect(page.canConfirm.value).toBe(true)
  page.confirmMigration()
  await confirm()
  expect(api.confirm).toHaveBeenCalledWith(
    'migration-1',
    expect.objectContaining({ receivedLinks: { received: { cardId: null } } }),
  )
})

it('从说明页重新打开同一READY任务恢复到已保存核对位置', async () => {
  const { page, api } = await openPage(reviewedFixture())
  expect(page.stepIndex.value).toBe(6)
  await page.goToStep(0)
  expect(page.stepIndex.value).toBe(0)
  await page.openJob('migration-1')
  expect(page.stepIndex.value).toBe(6)
  expect(page.choices.value).toEqual({ received: { cardId: 'one' } })
  expect(api.saveDraft).not.toHaveBeenCalled()
})

it('沿用3秒轮询更新写入估时，计数写满和核验阶段不会显示迁移完成或零秒', async () => {
  vi.useFakeTimers()
  let now = 0
  vi.spyOn(performance, 'now').mockImplementation(() => now)
  const { page, api, current, mount, unmount } = await openPage(fixture('RUNNING'))
  expect(page.stepIndex.value).toBe(7)
  expect(page.phase.value).toBe('写入新业务')
  expect(page.writeEstimate.value).toBe('正在估算写入剩余时间…')
  mount()
  for (let completed = 1; completed <= 5; completed++) {
    current.value.job.completed = completed
    now += 3000
    await vi.advanceTimersByTimeAsync(3000)
  }
  expect(api.get).toHaveBeenCalledTimes(6)
  expect(page.writeEstimate.value).toBe('写入预计还需约 1 分钟')
  current.value.job.completed = 12
  now += 3000
  await vi.advanceTimersByTimeAsync(3000)
  expect(page.phase.value).toBe('写入完成，正在核验')
  expect(page.writeEstimate.value).toBe('')
  expect(page.showWriteCount.value).toBe(true)
  current.value.job.stage = 'VERIFY'
  now += 3000
  await vi.advanceTimersByTimeAsync(3000)
  expect(page.phase.value).toBe('核验附件与原数据')
  expect(page.writeEstimate.value).toBe('')
  current.value.job.state = 'COMPLETED'
  current.value.job.stage = 'COMPLETE'
  now += 3000
  await vi.advanceTimersByTimeAsync(3000)
  expect(page.phase.value).toBe('迁移完成')
  unmount()
})

it('手动刷新、读取失败及暂停后重新执行均不继承上一次估时', async () => {
  let now = 0
  vi.spyOn(performance, 'now').mockImplementation(() => now)
  const { page, api, current } = await openPage(fixture('RUNNING'))
  async function advance() {
    current.value.job.completed++
    now += 15_000
    await page.readDetail(current.value.job.id)
  }
  await advance()
  expect(page.writeEstimate.value).toContain('写入预计还需约')
  await page.refresh()
  expect(page.writeEstimate.value).toBe('正在估算写入剩余时间…')
  await advance()
  expect(page.writeEstimate.value).toContain('写入预计还需约')
  api.get.mockRejectedValueOnce(new Error('connection failed'))
  await page.readDetail(current.value.job.id)
  expect(page.actionError.value).toBeTruthy()
  expect(page.writeEstimate.value).toBe('正在估算写入剩余时间…')
  await advance()
  expect(page.writeEstimate.value).toBe('正在估算写入剩余时间…')
  await advance()
  expect(page.writeEstimate.value).toContain('写入预计还需约')
  current.value.job.state = 'PAUSED'
  await page.readDetail(current.value.job.id)
  expect(page.writeEstimate.value).toBe('')
  api.continue.mockImplementationOnce(async () => {
    current.value.job = { ...current.value.job, state: 'RUNNING', version: 4 }
    return current.value.job
  })
  await page.continueMigration()
  expect(page.writeEstimate.value).toBe('正在估算写入剩余时间…')
})

it('慢请求期间沿用原轮询时钟隐藏过期估时，不发起叠加读取', async () => {
  vi.useFakeTimers()
  let now = 0
  vi.spyOn(performance, 'now').mockImplementation(() => now)
  const { page, api, current, mount, unmount } = await openPage(fixture('RUNNING'))
  now = 15_000
  current.value.job.completed = 3
  await page.readDetail(current.value.job.id)
  expect(page.writeEstimate.value).toContain('写入预计还需约')
  mount()
  let resolve!: (value: MigrationDetail) => void
  api.get.mockImplementationOnce(() => new Promise((done) => (resolve = done)))
  now = 18_000
  await vi.advanceTimersByTimeAsync(3000)
  const calls = api.get.mock.calls.length
  now = 33_000
  await vi.advanceTimersByTimeAsync(15_000)
  expect(api.get).toHaveBeenCalledTimes(calls)
  expect(page.writeEstimate.value).toBe('正在估算写入剩余时间…')
  resolve(structuredClone(current.value))
  await vi.advanceTimersByTimeAsync(0)
  expect(page.writeEstimate.value).toBe('正在估算写入剩余时间…')
  unmount()
})
