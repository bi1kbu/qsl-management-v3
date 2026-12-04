import { readFileSync } from 'node:fs'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import { ModuleKind, transpileModule } from 'typescript'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import type { Qso } from './api'
import type { EqslCard, EqslSendCandidate, EqslSendInput, EqslTask } from './eqsl-delivery-api'
import type { ElectronicCardRecord } from './card-records-api'
import { requestFailure, writeFailure } from './request-failure'
import { createSubmission } from './submission'
import { commandMustKeepOriginal } from './received-card-api'
import { useScopedRequest } from './use-scoped-request'
import { useEqslPreview } from './use-eqsl-preview'
import { cardListQuery } from './card-navigation'
import { eqslQrzApi } from './eqsl-qrz-api'
import { referenceApi } from './reference-api'
import { useBasicProfileContactBatch } from './use-basic-profile-contact-batch'

const scopes: vue.EffectScope[] = []
beforeEach(() => vi.useFakeTimers())
afterEach(() => {
  scopes.splice(0).forEach((scope) => scope.stop())
  vi.useRealTimers()
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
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
    callsignId: 'radio-a',
    instance: {
      callsignId: 'radio-a',
      blocked: false,
      permissions: { p03Operate: true, p03Manage: true },
    },
  })
  const emit = vi.fn()
  const router = { push: vi.fn(), resolve: vi.fn() }
  const dependencies: Record<string, unknown> = {
    vue: { ...vue, onMounted: () => {} },
    'vue-router': {
      useRoute: () => ({ params: { taskId: 'task-a', cardId: 'card-a' }, query: {} }),
      useRouter: () => router,
    },
    '@halo-dev/components': { Dialog: {} },
    '../api': { requestFailure, writeFailure },
    '../eqsl-qrz-api': { eqslQrzApi },
    '../use-basic-profile-contact-batch': { useBasicProfileContactBatch },
    '../eqsl-delivery-api': {
      eqslDeliveryApi: { sendCandidates: vi.fn().mockResolvedValue({ items: [] }), ...api },
    },
    '../qso-query-api': { qsoQueryApi: {} },
    '../qso-query': {},
    '../card-records-api': { cardRecordsApi: { list: vi.fn().mockResolvedValue({ items: [] }) } },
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
  kind: 'SEND',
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
  canCancel: false,
}

interface SendPage {
  canRead: vue.Ref<boolean>
  selected: vue.Ref<
    (EqslSendCandidate & { address: string; confirmed: boolean; duplicateRisk: boolean })[]
  >
  confirmedRecipientIds: vue.Ref<string[]>
  page: vue.Ref<number>
  keyword: vue.Ref<string>
  showSent: vue.Ref<boolean>
  mailTemplate: vue.Ref<{ id: string; name: string } | undefined>
  locked: vue.Ref<boolean>
  pending: vue.Ref<EqslSendInput | undefined>
  selectPage(checked: boolean): void
  search(): void
  changeAddress(cardId: string, value: string): void
  confirmRecipients(confirmed: boolean): void
  openRecipientProfile(item: SendPage['selected']['value'][number]): void
  getEmails(): Promise<void>
  prepare(): Promise<void>
}

function sendCandidate(
  cardId: string,
  selection: Partial<NonNullable<EqslSendCandidate['selection']>> = {},
) {
  return {
    card: { cardId } as ElectronicCardRecord,
    selection: {
      version: 1,
      businessRevision: `rev-${cardId}`,
      duplicateRiskRequired: false,
      ...selection,
    },
  }
}

const webSession = {
  method: 'WEB',
  version: 1,
  businessRevision: 'qrz-revision',
  webConfigured: true,
  xmlAvailable: false,
  batchIntervalSeconds: 5,
  updatedAt: null,
  auditPending: false,
} as const

it('获取邮箱按空白卡片的主体去重，回填后仍需确认，并在会话过期时暂停', async () => {
  vi.spyOn(eqslQrzApi, 'webSession').mockResolvedValue(webSession)
  const save = vi.spyOn(referenceApi, 'saveBasicProfileContact')
  save
    .mockResolvedValueOnce({ status: 'UPDATED', profileId: 'profile-a', email: 'ham@example.test' })
    .mockResolvedValueOnce({ status: 'WEB_SESSION_EXPIRED', profileId: null, email: null })
  const warning = vi.fn<(options: { onConfirm: () => void; confirmText: string }) => void>()
  const fixtures = [
    sendCandidate('a1', { recipientSubject: 'BI1ABC' }),
    sendCandidate('a2', { recipientSubject: 'BI1ABC' }),
    sendCandidate('a3', {
      recipientSubject: 'BI1ABC',
      suggestedRecipientAddress: 'keep@example.test',
    }),
    sendCandidate('b', { recipientSubject: 'BI1DEF' }),
    sendCandidate('c', { recipientSubject: 'BI1GHI' }),
  ]
  const { page } = setup<SendPage>(
    'views/EqslSend',
    { sendCandidates: vi.fn().mockResolvedValue({ items: fixtures }) },
    { '@halo-dev/components': { Dialog: { warning } } },
  )
  await settle()
  page.selectPage(true)
  expect(page.selected.value).toHaveLength(5)
  page.confirmRecipients(true)
  await page.getEmails()
  expect(eqslQrzApi.webSession).toHaveBeenCalledOnce()
  expect(warning.mock.lastCall?.[0].confirmText).toBe('获取电子邮箱')
  warning.mock.lastCall?.[0].onConfirm()
  await vi.advanceTimersByTimeAsync(0)
  expect(save.mock.calls).toEqual([['BI1ABC']])
  expect(page.selected.value.map(({ address, confirmed }) => [address, confirmed])).toEqual([
    ['ham@example.test', false],
    ['ham@example.test', false],
    ['keep@example.test', true],
    ['', false],
    ['', false],
  ])
  await vi.advanceTimersByTimeAsync(5000)
  expect(save.mock.calls).toEqual([['BI1ABC'], ['BI1DEF']])
  expect(warning.mock.lastCall?.[0].confirmText).toBe('前往呼号档案')
  expect(page.selected.value).toHaveLength(5)
})

it('缺少 QRZ 参数时直接引导到呼号档案的设置入口', async () => {
  vi.spyOn(eqslQrzApi, 'webSession').mockResolvedValue({ ...webSession, webConfigured: false })
  const save = vi.spyOn(referenceApi, 'saveBasicProfileContact')
  const warning = vi.fn<(options: { onConfirm: () => void; confirmText: string }) => void>()
  const { page, router } = setup<SendPage>(
    'views/EqslSend',
    {
      sendCandidates: vi
        .fn()
        .mockResolvedValue({ items: [sendCandidate('a', { recipientSubject: 'BI1ABC' })] }),
    },
    { '@halo-dev/components': { Dialog: { warning } } },
  )
  router.resolve.mockReturnValue({ href: '/qsl/shared-profiles?qrz=1' })
  const open = vi.fn()
  vi.stubGlobal('window', { open })
  await settle()
  page.selectPage(true)
  expect(page.selected.value).toHaveLength(1)
  await page.getEmails()
  expect(eqslQrzApi.webSession).toHaveBeenCalledOnce()
  expect(warning.mock.lastCall?.[0].confirmText).toBe('前往呼号档案')
  warning.mock.lastCall?.[0].onConfirm()
  expect(router.resolve).toHaveBeenCalledWith({ name: 'QslSharedProfiles', query: { qrz: '1' } })
  expect(open).toHaveBeenCalledWith('/qsl/shared-profiles?qrz=1', '_blank', 'noopener')
  expect(save).not.toHaveBeenCalled()
})
it('封锁实例停止新通联与制卡请求', async () => {
  const api = { buildCandidates: vi.fn() }
  const { page, props } = setup<{
    canRead: vue.Ref<boolean>
    canCreate: vue.Ref<boolean>
    loadQsos(): Promise<unknown> | void
  }>('views/EqslBuild', api)
  Object.assign(props.instance, { blocked: true })
  Object.assign(props.instance.permissions, {
    p03Operate: false,
    p03Manage: false,
    canContinueCards: true,
  })
  expect(page.canRead.value).toBe(true)
  expect(page.canCreate.value).toBe(false)
  await page.loadQsos()
  expect(api.buildCandidates).not.toHaveBeenCalled()
})
it('制卡默认隐藏已制卡通联，显示开关回到第一页', async () => {
  const api = {
    buildCandidates: vi
      .fn()
      .mockResolvedValue({ items: [], total: 0, builtCards: {}, pendingBuilds: {} }),
  }
  const { page } = setup<{
    qsoPage: vue.Ref<number>
    showBuilt: vue.Ref<boolean>
    loadQsos(): Promise<void>
  }>('views/EqslBuild', api)
  await page.loadQsos()
  expect(api.buildCandidates).toHaveBeenLastCalledWith(
    'radio-a',
    expect.objectContaining({ page: 1, includeBuilt: false }),
  )
  page.qsoPage.value = 2
  await settle()
  page.showBuilt.value = true
  await settle()
  expect(api.buildCandidates).toHaveBeenLastCalledWith(
    'radio-a',
    expect.objectContaining({ page: 1, includeBuilt: true }),
  )
})
it('已制卡和待确认的通联都不能通过当页全选重新加入任务', async () => {
  const api = {
    buildCandidates: vi.fn().mockResolvedValue({
      items: [{ qsoId: 'ready' }, { qsoId: 'draft' }, { qsoId: 'built' }],
      builtCards: { built: 'card-a' },
      pendingBuilds: { draft: { taskId: 'task-a', state: 'DRAFT' } },
    }),
  }
  const { page } = setup<{
    selected: vue.Ref<Qso[]>
    loadQsos(): Promise<void>
    selectPage(checked: boolean): void
  }>('views/EqslBuild', api)
  await page.loadQsos()
  page.selectPage(true)
  expect(page.selected.value.map((qso) => qso.qsoId)).toEqual(['ready'])
})
it('发卡默认只查询未发卡片，显示开关回到第一页', async () => {
  const api = { sendCandidates: vi.fn().mockResolvedValue({ items: [], total: 0 }) }
  const { page } = setup<SendPage>('views/EqslSend', api)
  expect(api.sendCandidates).toHaveBeenLastCalledWith(
    'radio-a',
    expect.objectContaining({
      page: 1,
      includeSent: false,
    }),
  )
  page.page.value = 2
  await settle()
  page.showSent.value = true
  await settle()
  expect(api.sendCandidates).toHaveBeenLastCalledWith(
    'radio-a',
    expect.objectContaining({
      page: 1,
      includeSent: true,
    }),
  )
})
it('卡图模板默认读取本实例可用项，翻页与搜索沿用同一筛选', async () => {
  const list = vi.fn().mockResolvedValue({ items: [], page: 1, size: 9, total: 0 })
  const { page } = setup<{
    page: vue.Ref<number>
    keyword: vue.Ref<string>
    search(): void
  }>(
    'components/EqslBuildTemplatePicker',
    {},
    { '../eqsl-template-api': { eqslTemplateApi: { list } } },
  )
  expect(list).toHaveBeenLastCalledWith('radio-a', {
    page: 1,
    size: 9,
    keyword: '',
    availableOnly: true,
  })
  page.page.value = 2
  await settle()
  expect(list).toHaveBeenLastCalledWith('radio-a', expect.objectContaining({ page: 2 }))
  page.keyword.value = '中文模板'
  page.search()
  await settle()
  expect(list).toHaveBeenLastCalledWith(
    'radio-a',
    expect.objectContaining({ page: 1, keyword: '中文模板', availableOnly: true }),
  )
})

it('制卡只提交所选通联及卡图模板', async () => {
  const api = { prepareBuild: vi.fn().mockResolvedValue({ ...task, kind: 'BUILD' }) }
  const { page, router } = setup<{
    selected: vue.Ref<Qso[]>
    imageTemplate: vue.Ref<{ id: string; name: string } | undefined>
    prepare(): Promise<void>
  }>('views/EqslBuild', api)
  page.selected.value = [{ qsoId: 'qso-a' } as Qso]
  page.imageTemplate.value = { id: 'image-a', name: '图片' }
  await page.prepare()
  expect(api.prepareBuild).toHaveBeenCalledWith('radio-a', {
    imageTemplateId: 'image-a',
    qsoIds: ['qso-a'],
    requestId: expect.any(String),
  })
  expect(router.push).toHaveBeenCalledWith(expect.objectContaining({ name: 'QslEqslBuildTask' }))
})
it('发卡任务结果未知时冻结卡片快照与邮箱，再次403仍以原请求重试', async () => {
  const api = { prepareSend: vi.fn().mockResolvedValue(task) }
  const { page, router, emit } = setup<SendPage>('views/EqslSend', api)
  page.selected.value = [
    {
      ...sendCandidate('card-a'),
      address: 'first@example.invalid',
      confirmed: true,
      duplicateRisk: false,
    },
  ]
  page.mailTemplate.value = { id: 'mail-a', name: '邮件' }
  api.prepareSend.mockRejectedValueOnce(failure(503))
  await page.prepare()
  expect(page.locked.value).toBe(true)
  const original = api.prepareSend.mock.calls[0]![1]
  page.selected.value[0]!.address = 'second@example.invalid'
  page.mailTemplate.value.id = 'mail-b'
  api.prepareSend.mockRejectedValueOnce(failure(403))
  await page.prepare()
  expect(emit).not.toHaveBeenCalled()
  await page.prepare()
  expect(api.prepareSend.mock.calls.map((call) => call[1])).toEqual([original, original, original])
  expect(page.pending.value).toBeUndefined()
  expect(router.push).toHaveBeenCalledWith(expect.objectContaining({ name: 'QslEqslTask' }))
})
it('变更收件地址立即撤销该条确认，未确认不能建立任务', async () => {
  const api = { prepareSend: vi.fn() }
  const { page } = setup<SendPage>('views/EqslSend', api)
  page.selected.value = [
    {
      ...sendCandidate('card-a'),
      address: 'first@example.invalid',
      confirmed: true,
      duplicateRisk: false,
    },
  ]
  page.mailTemplate.value = { id: 'mail-a', name: '邮件' }
  page.changeAddress('card-a', 'second@example.invalid')
  await page.prepare()
  expect(page.selected.value[0]!.confirmed).toBe(false)
  expect(api.prepareSend).not.toHaveBeenCalled()
})

it('表头可批量确认和取消已填写邮箱，补填或修改地址后仍须核对', () => {
  const { page } = setup<SendPage>('views/EqslSend', {})
  page.selected.value = [
    {
      ...sendCandidate('card-a'),
      address: 'first@example.invalid',
      confirmed: false,
      duplicateRisk: false,
    },
    {
      ...sendCandidate('card-b', { duplicateRiskRequired: true }),
      address: 'second@example.invalid',
      confirmed: false,
      duplicateRisk: false,
    },
    { ...sendCandidate('card-c'), address: ' ', confirmed: false, duplicateRisk: false },
  ]
  page.confirmRecipients(true)
  expect(page.confirmedRecipientIds.value).toEqual(['card-a', 'card-b'])
  expect(page.selected.value.map(({ confirmed }) => confirmed)).toEqual([true, true, false])
  expect(page.selected.value[1]!.duplicateRisk).toBe(false)
  page.changeAddress('card-a', 'updated@example.invalid')
  page.changeAddress('card-c', 'third@example.invalid')
  expect(page.confirmedRecipientIds.value).toEqual(['card-b'])
  page.confirmRecipients(false)
  expect(page.confirmedRecipientIds.value).toEqual([])
})

it('收件人档案在新标签页打开，缺少档案时带入主体查询并保留发卡选择', () => {
  const open = vi.fn()
  vi.stubGlobal('window', { open })
  const { page, router } = setup<SendPage>('views/EqslSend', {})
  router.resolve.mockReturnValueOnce({ href: '/console/qsl-reference/profiles/profile-b' })
  router.resolve.mockReturnValueOnce({ href: '/console/qsl-reference/profiles?subject=BB2BB' })
  const selected = {
    ...sendCandidate('card-a', { recipientSubject: 'BB2BB', recipientProfileId: 'profile-b' }),
    address: 'temporary@example.invalid',
    confirmed: true,
    duplicateRisk: false,
  }
  page.selected.value = [selected]
  page.openRecipientProfile(page.selected.value[0]!)
  expect(router.resolve).toHaveBeenCalledWith({
    name: 'QslSharedProfileDetail',
    params: { profileId: 'profile-b' },
  })
  expect(open).toHaveBeenCalledWith(
    '/console/qsl-reference/profiles/profile-b',
    '_blank',
    'noopener',
  )

  page.openRecipientProfile({
    ...selected,
    selection: { ...selected.selection, recipientProfileId: null },
  })
  expect(router.resolve).toHaveBeenLastCalledWith({
    name: 'QslSharedProfiles',
    query: { subject: 'BB2BB' },
  })
  expect(open).toHaveBeenLastCalledWith(
    '/console/qsl-reference/profiles?subject=BB2BB',
    '_blank',
    'noopener',
  )
  expect(page.selected.value).toEqual([selected])
})

it('发卡全选本页只选择可发卡片，翻页和筛选后可在同一任务使用原邮箱或临时地址', async () => {
  const first = sendCandidate('card-a', { suggestedRecipientAddress: 'profile@example.invalid' })
  const second = sendCandidate('card-b', {
    suggestedRecipientAddress: 'second@example.invalid',
    duplicateRiskRequired: true,
  })
  const api = {
    sendCandidates: vi
      .fn()
      .mockResolvedValueOnce({
        items: [first, sendCandidate('blocked', { unavailableReason: '电子卡正在发送' })],
      })
      .mockResolvedValueOnce({ items: [second] })
      .mockResolvedValue({ items: [] }),
    prepareSend: vi.fn().mockResolvedValue(task),
  }
  const { page } = setup<SendPage>('views/EqslSend', api)
  await settle()
  page.selectPage(true)
  expect(page.selected.value.map((item) => item.card.cardId)).toEqual(['card-a'])
  expect(page.selected.value[0]!.address).toBe('profile@example.invalid')
  page.changeAddress('card-a', 'just-this-send@example.invalid')
  page.page.value = 2
  await settle()
  page.selectPage(true)
  page.selectPage(false)
  expect(page.selected.value.map((item) => item.card.cardId)).toEqual(['card-a'])
  page.selectPage(true)
  page.keyword.value = 'TEST2'
  page.search()
  await settle()
  expect(api.sendCandidates).toHaveBeenLastCalledWith(
    'radio-a',
    expect.objectContaining({ page: 1, keyword: 'TEST2' }),
  )
  expect(first.selection.suggestedRecipientAddress).toBe('profile@example.invalid')
  for (const item of page.selected.value) item.confirmed = true
  page.mailTemplate.value = { id: 'mail-a', name: '邮件' }
  await page.prepare()
  expect(api.prepareSend).not.toHaveBeenCalled()
  page.selected.value[1]!.duplicateRisk = true
  await page.prepare()
  expect(api.prepareSend.mock.calls[0]?.[1].items).toEqual([
    {
      cardId: 'card-a',
      version: 1,
      businessRevision: 'rev-card-a',
      recipientAddress: 'just-this-send@example.invalid',
      confirmDuplicateRisk: false,
    },
    {
      cardId: 'card-b',
      version: 1,
      businessRevision: 'rev-card-b',
      recipientAddress: 'second@example.invalid',
      confirmDuplicateRisk: true,
    },
  ])
})

interface TaskPage {
  load(): Promise<void>
  act(action: 'confirm' | 'continue' | 'cancel'): Promise<void>
  requestCancel(): void
  checkBuildItem(number: number, checked: boolean): void
  checkAllBuildItems(checked: boolean): void
  reviewed: vue.Ref<boolean>
  needsReload: vue.Ref<boolean>
  task: ReturnType<typeof useScopedRequest<EqslTask>>
}

it('制卡确认只提交勾选项，变更勾选后须重新核对', async () => {
  const draft = { ...task, kind: 'BUILD' as const, canCancel: true }
  const api = {
    task: vi.fn().mockResolvedValue(draft),
    items: vi.fn().mockResolvedValue({
      items: [1, 2, 3].map((number) => ({ number, state: 'WAITING' })),
      page: 1,
      size: 100,
      total: 3,
    }),
    taskAction: vi.fn().mockResolvedValue({ ...draft, state: 'RUNNING', canConfirm: false }),
  }
  const { page } = setup<TaskPage>('views/EqslTask', api)
  await page.load()
  page.reviewed.value = true
  await page.act('confirm')
  expect(api.taskAction).not.toHaveBeenCalled()
  page.checkAllBuildItems(true)
  page.reviewed.value = true
  page.checkBuildItem(2, false)
  expect(page.reviewed.value).toBe(false)
  page.reviewed.value = true
  await page.act('confirm')
  expect(api.taskAction).toHaveBeenCalledWith('radio-a', 'task-a', 'confirm', {
    version: 1,
    businessRevision: 'rev-a',
    selectedItemNumbers: [1, 3],
  })
})

it('取消制卡任务前提示保留已生成卡片，并按当前任务版本提交一次', async () => {
  const draft = { ...task, kind: 'BUILD' as const, canCancel: true }
  const warning = vi.fn()
  const api = {
    task: vi.fn().mockResolvedValue(draft),
    items: vi.fn().mockResolvedValue({ items: [], page: 1, size: 100, total: 0 }),
    taskAction: vi.fn().mockResolvedValue({ ...draft, state: 'CANCELLED', canCancel: false }),
  }
  const { page } = setup<TaskPage>('views/EqslTask', api, {
    '@halo-dev/components': { Dialog: { warning } },
  })
  await page.load()
  page.requestCancel()
  expect(api.taskAction).not.toHaveBeenCalled()
  expect(warning).toHaveBeenCalledWith(expect.objectContaining({ confirmType: 'danger' }))
  const confirmation = warning.mock.calls[0]?.[0]
  confirmation.onConfirm()
  await settle()
  expect(api.taskAction).toHaveBeenCalledWith('radio-a', 'task-a', 'cancel', {
    version: 1,
    businessRevision: 'rev-a',
  })
  expect(page.task.data.value?.state).toBe('CANCELLED')
  await page.act('cancel')
  expect(api.taskAction).toHaveBeenCalledTimes(1)
})

it('暂停后等待最后一项结束才显示取消资格', async () => {
  const paused = {
    ...task,
    kind: 'BUILD' as const,
    state: 'PAUSED' as const,
    canConfirm: false,
    canContinue: false,
    canCancel: false,
  }
  const api = {
    task: vi
      .fn()
      .mockResolvedValueOnce(paused)
      .mockResolvedValue({ ...paused, canContinue: true, canCancel: true }),
    items: vi.fn().mockResolvedValue({ items: [], page: 1, size: 100, total: 0 }),
  }
  const { page } = setup<TaskPage>('views/EqslTask', api)
  await page.load()
  expect(page.task.data.value?.canCancel).toBe(false)
  vi.advanceTimersByTime(3000)
  await settle()
  expect(page.task.data.value?.canCancel).toBe(true)
})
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
