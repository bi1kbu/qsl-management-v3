import { readFileSync } from 'node:fs'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import { ModuleKind, transpileModule } from 'typescript'
import { afterEach, expect, it, vi } from 'vitest'
import { requestFailure, writeFailure } from './request-failure'
import { useScopedRequest } from './use-scoped-request'
import { createSubmission } from './submission'
import {
  selfWriteUnknown,
  invitationCommand,
  claimStates,
  receivingMethods,
  type ClaimApply,
  type SelfProfile,
  type SelfAddressInput,
  type InvitationCommand,
  type RegistrationInvitation,
  type ClaimReview,
  type InvitationRevocation,
  type InvitationRevocationInput,
} from './self-profile-api'

const scopes: vue.EffectScope[] = []
afterEach(() => scopes.splice(0).forEach((scope) => scope.stop()))
const failure = (status: number) => ({
  isAxiosError: true,
  response: { status, data: { message: `HTTP ${status}` } },
})
function setup<T>(
  file: string,
  api: Record<string, unknown>,
  props: Record<string, unknown> = {},
  extra: Record<string, unknown> = {},
) {
  const source = readFileSync(new URL(file, import.meta.url), 'utf8')
  const script = compileScript(parse(source, { filename: file }).descriptor, { id: file })
  const js = transpileModule(script.content, {
    compilerOptions: { module: ModuleKind.CommonJS },
  }).outputText
  const dialog = vi.fn<(value: { onConfirm(): void; onCancel?(): void }) => void>()
  const modules: Record<string, unknown> = {
    vue: { ...vue, onMounted: () => {}, onUnmounted: () => {} },
    '@halo-dev/components': { Dialog: { warning: dialog } },
    '../self-profile-api': {
      ...api,
      selfWriteUnknown,
      invitationCommand,
      claimStates,
      receivingMethods,
    },
    '../request-failure': { requestFailure, writeFailure },
    '../use-scoped-request': { useScopedRequest },
    '../use-unsaved-form': { useUnsavedForm: () => {} },
    ...extra,
  }
  const exported = {} as { default: { setup(props: unknown, context: unknown): T } }
  new Function('require', 'exports', js)((id: string) => {
    if (id.endsWith('.vue')) return { default: {} }
    if (!(id in modules)) throw new Error(`Unknown dependency ${id}`)
    return modules[id]
  }, exported)
  const scope = vue.effectScope()
  scopes.push(scope)
  const emit = vi.fn()
  return {
    page: scope.run(() => exported.default.setup(vue.reactive(props), { expose: () => {}, emit }))!,
    dialog,
    emit,
  }
}
const profile = (): SelfProfile => ({
  claimId: 'claim',
  subject: 'AA1AA',
  version: 4,
  email: null,
  phone: null,
  receivingMethod: null,
  receivingBureauId: null,
  receivingBureauName: null,
  candidates: [],
  addresses: [],
  defaultAddressId: null,
  auditPending: false,
})

it('本人邮箱和地址冲突后冻结修改，重新读取核对前不会重复保存', async () => {
  const address = vi.fn().mockRejectedValue(failure(409))
  const api = { address, profile: vi.fn().mockResolvedValue({ ...profile(), version: 6 }) }
  const { page, dialog } = setup<{
    edit(kind: string): Promise<void>
    save(): Promise<void>
    reload(): Promise<void>
    address: vue.Ref<SelfAddressInput>
    blocked: vue.Ref<boolean>
    profile: vue.Ref<SelfProfile>
  }>('./components/SelfProfileEditor.vue', { selfProfileApi: api }, { initial: profile() })
  await page.edit('address')
  page.address.value = {
    recipient: '本人',
    country: null,
    address: '完整地址',
    postalCode: null,
    phone: null,
    email: null,
    instructions: '请先联系',
  }
  await page.save()
  await page.save()
  expect(address).toHaveBeenCalledTimes(1)
  expect(address).toHaveBeenCalledWith('claim', undefined, 4, page.address.value)
  expect(page.blocked.value).toBe(true)
  const reload = page.reload()
  dialog.mock.calls.at(-1)![0].onConfirm()
  await reload
  expect(page.profile.value.version).toBe(6)
  expect(page.blocked.value).toBe(false)
})

it('撤回本人权限后不保留可见资料，也不继续提交', async () => {
  const api = { contact: vi.fn().mockRejectedValue(failure(403)) }
  const { page } = setup<{
    edit(kind: string): Promise<void>
    save(): Promise<void>
    email: vue.Ref<string>
    forbidden: vue.Ref<boolean>
  }>('./components/SelfProfileEditor.vue', { selfProfileApi: api }, { initial: profile() })
  await page.edit('contact')
  page.email.value = 'a@example.test'
  await page.save()
  await page.save()
  expect(page.forbidden.value).toBe(true)
  expect(api.contact).toHaveBeenCalledTimes(1)
})

it('申请结果未知保留原requestId和原内容；重试不会换成新申请', async () => {
  const api = { apply: vi.fn().mockRejectedValue(failure(503)) }
  const { page } = setup<{
    form: vue.Ref<{ subject: string; reason: string }>
    pending: vue.Ref<ClaimApply>
    apply(): Promise<void>
  }>('./views/SelfProfiles.vue', { selfProfileApi: api })
  page.form.value = { subject: 'AA1AA', reason: '本人申请' }
  await page.apply()
  const command = page.pending.value
  page.form.value.subject = 'BB2BB'
  await page.apply()
  expect(api.apply.mock.calls[1][0]).toEqual(command)
  expect(command.subject).toBe('AA1AA')
})

it('过时呼号详情返回不覆盖后来展开的另一个呼号', async () => {
  let resolveFirst!: (value: unknown) => void
  const api = {
    claim: vi.fn().mockImplementation((id: string) =>
      id === 'first'
        ? new Promise((resolve) => {
            resolveFirst = resolve
          })
        : Promise.resolve({ claimId: id, canMaintain: false }),
    ),
  }
  const { page } = setup<{
    open(id: string): Promise<void>
    selectedId: vue.Ref<string>
    detail: ReturnType<typeof useScopedRequest<{ claim: { claimId: string } }>>
  }>('./views/SelfProfiles.vue', { selfProfileApi: api })
  const first = page.open('first')
  await vue.nextTick()
  await page.open('second')
  resolveFirst({ claimId: 'first', canMaintain: false })
  await first
  expect(page.selectedId.value).toBe('second')
  expect(page.detail.data.value?.claim.claimId).toBe('second')
})

it('仅有一个有效认领时自动展开，并尊重用户之后主动收起', async () => {
  const claim = { claimId: 'claim', state: 'APPROVED', canMaintain: true }
  const api = {
    claims: vi.fn().mockResolvedValue({
      items: [{ claimId: 'earlier', state: 'REJECTED', canMaintain: false }, claim],
      soleMaintainable: { claimId: 'claim', page: 1 },
    }),
    claim: vi.fn().mockResolvedValue(claim),
    profile: vi.fn().mockResolvedValue(profile()),
  }
  const { page } = setup<{
    loadWithDefault(): Promise<void>
    open(id: string): Promise<void>
    selectedId: vue.Ref<string | undefined>
  }>('./views/SelfProfiles.vue', { selfProfileApi: api })

  await page.loadWithDefault()
  expect(page.selectedId.value).toBe('claim')
  expect(api.profile).toHaveBeenCalledExactlyOnceWith('claim')
  await page.open('claim')
  await page.loadWithDefault()
  expect(page.selectedId.value).toBeUndefined()
  expect(api.profile).toHaveBeenCalledTimes(1)
})

it('有效认领在后续页时读取其所在页；没有唯一认领时保持收起', async () => {
  const claim = { claimId: 'claim', state: 'APPROVED', canMaintain: true }
  const api = {
    claims: vi
      .fn()
      .mockResolvedValueOnce({ items: [], soleMaintainable: null })
      .mockResolvedValueOnce({ items: [], soleMaintainable: { claimId: 'claim', page: 2 } })
      .mockResolvedValueOnce({ items: [claim], soleMaintainable: null }),
    claim: vi.fn().mockResolvedValue(claim),
    profile: vi.fn().mockResolvedValue(profile()),
  }
  const { page } = setup<{
    loadWithDefault(): Promise<void>
    selectedId: vue.Ref<string | undefined>
    page: vue.Ref<number>
  }>('./views/SelfProfiles.vue', { selfProfileApi: api })

  await page.loadWithDefault()
  expect(page.selectedId.value).toBeUndefined()
  expect(api.profile).not.toHaveBeenCalled()
  await page.loadWithDefault()
  expect(api.claims.mock.calls.map(([page]) => page)).toEqual([1, 1, 2])
  expect(page.page.value).toBe(2)
  expect(page.selectedId.value).toBe('claim')
})

it('缺少可用收件地址时提示，保存完整地址后提醒消失', async () => {
  const base = {
    id: 'address',
    recipient: null,
    country: null,
    address: '已填写街道地址',
    postalCode: null,
    phone: null,
    email: null,
    instructions: null,
    deleted: false,
  }
  const initial = {
    ...profile(),
    receivingMethod: 'DIRECT',
    defaultAddressId: base.id,
    addresses: [base, { ...base, id: 'old', recipient: '收件人', deleted: true }],
  }
  const complete = { ...initial, addresses: [{ ...base, recipient: '收件人' }] }
  const api = { profile: vi.fn().mockResolvedValue(complete) }
  const { page } = setup<{ needsAddress: vue.Ref<boolean>; reload(): Promise<void> }>(
    './components/SelfProfileEditor.vue',
    { selfProfileApi: api },
    { initial },
  )
  expect(page.needsAddress.value).toBe(true)
  await page.reload()
  expect(page.needsAddress.value).toBe(false)
})

it('非直邮只保存接收方式和选定卡片局，联系资料缺项独立提示', async () => {
  const receiving = vi
    .fn()
    .mockResolvedValue({ ...profile(), receivingMethod: 'BURO', receivingBureauId: 'b1' })
  const list = vi.fn().mockResolvedValue({ items: [], page: 1, size: 20, total: 0 })
  const { page } = setup<{
    edit(kind: string): Promise<void>
    save(): Promise<void>
    receivingMethod: vue.Ref<string>
    bureauId: vue.Ref<string>
    needsAddress: vue.Ref<boolean>
    needsContact: vue.Ref<boolean>
  }>(
    './components/SelfProfileEditor.vue',
    { selfProfileApi: { receiving, bureaus: list } },
    { initial: profile() },
  )
  await page.edit('receiving')
  page.receivingMethod.value = 'BURO'
  await vue.nextTick()
  expect(list).toHaveBeenCalledWith('claim', '', 1)
  await page.save()
  expect(receiving).not.toHaveBeenCalled()
  page.bureauId.value = 'b1'
  await page.save()
  expect(receiving).toHaveBeenCalledWith('claim', 4, { method: 'BURO', bureauId: 'b1' })
  expect(page.needsAddress.value).toBe(false)
  expect(page.needsContact.value).toBe(true)
})

it('邀请码未知写保持原token且无资格时不能再生成', async () => {
  const list = { eligible: true, activeCount: 0, maxActive: 5, items: [] }
  const api = {
    list: vi.fn().mockResolvedValue(list),
    create: vi.fn().mockRejectedValue(failure(503)),
  }
  const { page } = setup<{
    load(): Promise<void>
    create(): Promise<void>
    pending: vue.Ref<InvitationCommand>
    records: ReturnType<typeof useScopedRequest<typeof list>>
  }>('./views/RegistrationInvitations.vue', { invitationApi: api })
  await page.load()
  await page.create()
  const original = page.pending.value
  await page.create()
  expect(api.create.mock.calls[1][0]).toEqual(original)
  page.records.data.value = { ...list, eligible: false }
  await page.create()
  expect(api.create).toHaveBeenCalledTimes(2)
})

it('邀请码以起止时间和本地时刻显示剩余时间，终止状态不倒计时', () => {
  const { page } = setup<{
    now: vue.Ref<number>
    remainingTime(item: Pick<RegistrationInvitation, 'state' | 'createdAt' | 'expiresAt'>): string
  }>('./views/RegistrationInvitations.vue', {})
  const invitation = {
    state: 'AVAILABLE',
    createdAt: '2026-11-24T12:30:00Z',
    expiresAt: '2026-12-01T12:30:00Z',
  } as const
  page.now.value = Date.parse('2026-11-24T12:00:00Z')
  expect(page.remainingTime(invitation)).toBe('剩余 7 天')
  page.now.value = Date.parse('2026-11-30T10:15:00Z')
  expect(page.remainingTime(invitation)).toBe('剩余 1 天 2 小时 15 分钟')
  expect(page.remainingTime({ ...invitation, state: 'USED' })).toBe('')
  page.now.value = Date.parse('2026-12-01T12:29:59Z')
  expect(page.remainingTime(invitation)).toBe('剩余不足 1 分钟')
  page.now.value = Date.parse(invitation.expiresAt)
  expect(page.remainingTime(invitation)).toBe('按本地时间已到期')
})

it.each(['USED', 'REVOKING'])('邀请码变为不可用状态%s后停止显示原码和链接', async (state) => {
  const api = {
    list: vi.fn().mockResolvedValue({
      eligible: true,
      activeCount: 0,
      maxActive: 5,
      items: [{ id: 'one', state }],
    }),
  }
  const { page } = setup<{ load(): Promise<void>; codes: vue.Ref<Record<string, string>> }>(
    './views/RegistrationInvitations.vue',
    { invitationApi: api },
  )
  page.codes.value = { one: 'AX1H2N4P' }
  await page.load()
  expect(page.codes.value).toEqual({})
})

it('邀请码翻页仍能找回同页会话中已生成的码', async () => {
  const api = {
    list: vi.fn().mockResolvedValue({
      eligible: true,
      activeCount: 1,
      maxActive: 5,
      items: [{ id: 'other', state: 'EXPIRED' }],
      page: 2,
      size: 20,
      total: 21,
    }),
  }
  const { page } = setup<{
    changePage(value: number): Promise<void>
    codes: vue.Ref<Record<string, string>>
  }>('./views/RegistrationInvitations.vue', { invitationApi: api })
  page.codes.value = { first: 'AX1H2N4P' }
  await page.changePage(2)
  expect(api.list).toHaveBeenCalledWith(2)
  expect(page.codes.value.first).toBe('AX1H2N4P')
})

it('邀请人可以分别复制新生成的短码和完整链接', async () => {
  const item = { id: 'first', state: 'AVAILABLE' }
  const api = {
    list: vi
      .fn()
      .mockResolvedValue({ eligible: true, activeCount: 1, maxActive: 5, items: [item] }),
    create: vi.fn((_input: InvitationCommand) => Promise.resolve(item)),
  }
  const writeText = vi.fn().mockResolvedValue(undefined)
  vi.stubGlobal('window', { location: { origin: 'https://radio.example.invalid' } })
  vi.stubGlobal('navigator', { clipboard: { writeText } })
  try {
    const { page } = setup<{
      load(): Promise<void>
      create(): Promise<void>
      codes: vue.Ref<Record<string, string>>
      invitationLink(code: string): string
      copy(value: string, label: '邀请码' | '邀请链接'): Promise<void>
    }>('./views/RegistrationInvitations.vue', { invitationApi: api })
    await page.load()
    await page.create()
    const code = page.codes.value.first
    expect(code).toBe(api.create.mock.calls[0][0].token)
    await page.copy(code, '邀请码')
    await page.copy(page.invitationLink(code), '邀请链接')
    expect(writeText.mock.calls).toEqual([
      [code],
      [`https://radio.example.invalid/qsl/invite#${code}`],
    ])
  } finally {
    vi.unstubAllGlobals()
  }
})

it('后台刷新沿用已应用筛选，未提交选择不暗中切换列表', async () => {
  const api = { list: vi.fn().mockResolvedValue({ items: [], page: 1, size: 20, total: 0 }) }
  const { page } = setup<{
    state: vue.Ref<string>
    load(): Promise<void>
    filter(): Promise<void>
  }>('./components/ProfileClaimReviews.vue', { profileClaimApi: api }, { superuser: false })
  page.state.value = 'REJECTED'
  await page.load()
  expect(api.list).toHaveBeenLastCalledWith('PENDING', 1)
  await page.filter()
  expect(api.list).toHaveBeenLastCalledWith('REJECTED', 1)
})

it('呼号管理员不能读取或保存仅超管的审核邮箱', async () => {
  const api = { settings: vi.fn(), saveSettings: vi.fn() }
  const { page } = setup<{ loadSettings(): Promise<void>; saveSettings(): Promise<void> }>(
    './components/ProfileClaimReviews.vue',
    { profileClaimApi: api },
    { superuser: false },
  )
  await page.loadSettings()
  await page.saveSettings()
  expect(api.settings).not.toHaveBeenCalled()
  expect(api.saveSettings).not.toHaveBeenCalled()
})

it('审批响应未知冻结原双版本命令并按原内容重试', async () => {
  const api = { decide: vi.fn().mockRejectedValue(failure(503)) }
  const { page } = setup<{
    submit(command: unknown): Promise<void>
    pending: vue.Ref<{ id: string; action: string; input: unknown }>
    detail: ReturnType<typeof useScopedRequest<ClaimReview>>
  }>('./components/ProfileClaimReviews.vue', { profileClaimApi: api }, { superuser: false })
  const command = {
    id: 'claim',
    action: 'approve',
    input: { version: 4, businessRevision: 'revision', reason: '已核实' },
  }
  await page.submit(command)
  expect(page.pending.value).toEqual(command)
  await page.submit(page.pending.value)
  expect(api.decide.mock.calls[1]).toEqual(['claim', 'approve', command.input])
})

it('普通操作员保留档案页但不能切到审核，失权后返回原档案页', async () => {
  const { page } = setup<{
    changeTab(value: string): Promise<void>
    reviewDenied(): void
    tab: vue.Ref<string>
    capabilities: ReturnType<typeof useScopedRequest<{ canCreate: boolean }>>
  }>(
    './views/SharedProfiles.vue',
    {},
    {},
    {
      'vue-router': { useRouter: () => ({ push: vi.fn() }) },
      '../api': { api: { instances: vi.fn() } },
      '../reference-api': {
        referenceApi: {
          profiles: vi.fn().mockResolvedValue({ items: [], page: 1, size: 20, total: 0 }),
        },
      },
      '../submission': { createSubmission },
    },
  )
  page.capabilities.data.value = { canCreate: false }
  await page.changeTab('claims')
  expect(page.tab.value).toBe('profiles')
  page.capabilities.data.value = { canCreate: true }
  await page.changeTab('claims')
  expect(page.tab.value).toBe('claims')
  page.reviewDenied()
  expect(page.tab.value).toBe('profiles')
  expect(page.capabilities.data.value).toBeUndefined()
})

const sponsor = { username: 'old-account', createdAt: '2026-01-01T00:00:00Z' }
function revocationTask(overrides: Partial<InvitationRevocation> = {}): InvitationRevocation {
  return {
    id: 'task',
    state: 'PENDING',
    account: sponsor,
    source: 'MANUAL',
    cutoff: '2026-11-24T01:00:00Z',
    reason: '人工核实',
    createdAt: '2026-11-24T01:00:00Z',
    completedAt: null,
    error: null,
    auditPending: false,
    canContinue: false,
    ...overrides,
  }
}

it('人工撤码未知写保留原账号创建身份、原因及请求编号', async () => {
  const api = { create: vi.fn().mockRejectedValue(failure(503)) }
  const { page } = setup<{
    submit(command: InvitationRevocationInput): Promise<void>
    pending: vue.Ref<InvitationRevocationInput>
  }>(
    './components/ProfileInvitationRevocation.vue',
    { invitationRevocationApi: api },
    { account: sponsor },
  )
  const command = {
    requestId: 'original',
    username: sponsor.username,
    accountCreatedAt: sponsor.createdAt,
    reason: '插件停用期间人工核实',
  }
  await page.submit(command)
  await page.submit(page.pending.value)
  expect(page.pending.value).toEqual(command)
  expect(api.create.mock.calls[1][0]).toEqual(command)
})

it('人工撤码须填写原因并在确认中展示固定旧账号身份', async () => {
  const api = {
    list: vi.fn().mockResolvedValue({ items: [], page: 1, size: 20, total: 0 }),
    create: vi.fn(),
  }
  const { page, dialog } = setup<{
    load(): Promise<void>
    create(): void
    reason: vue.Ref<string>
  }>(
    './components/ProfileInvitationRevocation.vue',
    { invitationRevocationApi: api },
    { account: sponsor },
  )
  await page.load()
  page.create()
  expect(dialog).not.toHaveBeenCalled()
  page.reason.value = '人工核实'
  page.create()
  expect(dialog.mock.calls[0][0]).toMatchObject({
    confirmType: 'danger',
    description: expect.stringContaining(sponsor.createdAt),
  })
  expect(api.create).not.toHaveBeenCalled()
})

it('读取同名新身份的任务不能替换当前旧身份任务', async () => {
  const api = {
    get: vi.fn().mockResolvedValue(
      revocationTask({
        account: { username: sponsor.username, createdAt: '2026-11-24T02:00:00Z' },
      }),
    ),
  }
  const { page } = setup<{
    read(id: string): Promise<void>
    task: vue.Ref<InvitationRevocation | undefined>
    error: vue.Ref<string>
  }>(
    './components/ProfileInvitationRevocation.vue',
    { invitationRevocationApi: api },
    { account: sponsor },
  )
  await page.read('other-task')
  expect(page.task.value).toBeUndefined()
  expect(page.error.value).toContain('其他账号身份')
})

it('续办结果未知先刷新原任务，不把PENDING当作已完成或重复续办', async () => {
  const api = {
    continue: vi.fn().mockRejectedValue(failure(503)),
    get: vi.fn().mockResolvedValue(revocationTask({ state: 'COMPLETED' })),
  }
  const { page } = setup<{
    proceed(): Promise<void>
    read(id: string): Promise<void>
    task: vue.Ref<InvitationRevocation>
    unknown: vue.Ref<boolean>
  }>(
    './components/ProfileInvitationRevocation.vue',
    { invitationRevocationApi: api },
    { account: sponsor },
  )
  page.task.value = revocationTask({ state: 'FAILED', canContinue: true })
  await page.proceed()
  await page.proceed()
  expect(api.continue).toHaveBeenCalledTimes(1)
  expect(page.unknown.value).toBe(true)
  await page.read('task')
  expect(page.task.value.state).toBe('COMPLETED')
  expect(page.unknown.value).toBe(false)
  await page.proceed()
  expect(api.continue).toHaveBeenCalledTimes(1)
})

it('已发现未完成撤码任务时引导原任务，不重新创建', async () => {
  const api = {
    list: vi.fn().mockResolvedValue({ items: [revocationTask()], page: 1, size: 20, total: 1 }),
    create: vi.fn(),
  }
  const { page, dialog } = setup<{
    load(): Promise<void>
    create(): void
    reason: vue.Ref<string>
  }>(
    './components/ProfileInvitationRevocation.vue',
    { invitationRevocationApi: api },
    { account: sponsor },
  )
  await page.load()
  page.reason.value = '另一原因'
  page.create()
  expect(dialog).not.toHaveBeenCalled()
  expect(api.create).not.toHaveBeenCalled()
})

function sharedProfilePage(claimed: boolean, canDelete: boolean, deleted = false) {
  const data = vue.shallowRef({
    id: 'shared-profile',
    version: 4,
    subject: 'AA1AA',
    note: '',
    email: '',
    claimed,
    canDelete,
    deleted,
    auditPending: false,
    canRetryAudit: false,
  })
  const profileState = vi.fn().mockResolvedValue(data.value)
  const detail = {
    data,
    busy: vue.ref(false),
    clear: vi.fn(),
    load: vi.fn().mockImplementation(async () => data.value),
    perform: async (action: () => Promise<unknown>) => {
      await action()
      return true
    },
  }
  const result = setup<{ state(): void }>(
    './views/SharedProfileDetail.vue',
    {},
    {},
    {
      'vue-router': { useRoute: () => ({ params: { profileId: 'shared-profile' } }) },
      '../reference-api': { referenceApi: { profileState, profile: vi.fn() } },
      '../use-reference-detail': { useReferenceDetail: () => detail },
      '../use-time-display': { useTimeDisplay: () => ({ timeZone: vue.ref('UTC') }) },
      '../time-display': {},
    },
  )
  return { ...result, data, profileState }
}

it('已认领档案无服务端删除能力时不显示确认也不提交删除', () => {
  const { page, dialog, profileState } = sharedProfilePage(true, false)
  page.state()
  expect(dialog).not.toHaveBeenCalled()
  expect(profileState).not.toHaveBeenCalled()
})

it('未认领档案保留原软删除操作与版本命令', async () => {
  const { page, dialog, profileState } = sharedProfilePage(false, true)
  page.state()
  await dialog.mock.calls[0][0].onConfirm()
  expect(profileState).toHaveBeenCalledWith('shared-profile', 4, true)
})

it('超管删除已认领档案告知解除绑定及撤码，确认期间记录改变不提交旧操作', async () => {
  const { page, dialog, profileState, data } = sharedProfilePage(true, true)
  page.state()
  expect(dialog.mock.calls[0][0]).toMatchObject({
    confirmType: 'danger',
    description: expect.stringContaining('同时解除该呼号的认领绑定'),
  })
  expect(dialog.mock.calls[0][0]).toMatchObject({
    description: expect.stringContaining('全部未用邀请码'),
  })
  data.value = { ...data.value, version: 6, canDelete: false }
  await dialog.mock.calls[0][0].onConfirm()
  expect(profileState).not.toHaveBeenCalled()
})

it('恢复共享档案沿用原入口且说明已解除认领不会自动恢复', async () => {
  const { page, dialog, profileState } = sharedProfilePage(false, false, true)
  page.state()
  expect(dialog.mock.calls[0][0]).toMatchObject({
    description: expect.stringContaining('已解除的认领不会自动恢复'),
  })
  await dialog.mock.calls[0][0].onConfirm()
  expect(profileState).toHaveBeenCalledWith('shared-profile', 4, false)
})

it.each([
  { detach: false, matches: false },
  { detach: true, matches: true },
])('本人认领逐项核对不改变实例整包解绑决定：%j', async ({ detach, matches }) => {
  const api = {
    restore: vi.fn().mockResolvedValue({ id: 'restore-job' }),
    list: vi.fn().mockResolvedValue({ jobs: [], policies: [], maintaining: false }),
  }
  const { page } = setup<{
    detail: vue.Ref<unknown>
    confirmRestore: vue.Ref<boolean>
    restore(): void
  }>(
    './views/Backup.vue',
    {},
    {},
    {
      '../backup-api': { backupApi: api },
      '../use-list-expansion': {
        useListExpansion: () => ({ expandedId: vue.ref(), toggle: vi.fn() }),
      },
      '../use-time-display': { useTimeDisplay: () => ({ timeZone: vue.ref('UTC') }) },
      '../time-display': {},
    },
  )
  page.detail.value = {
    job: { id: 'restore-job' },
    preview: {
      detachAccounts: detach,
      missingAttachments: [],
      accounts: [],
      profileClaims: [
        {
          claimId: 'claim',
          subject: 'AA1AA',
          account: {
            username: 'owner',
            sourceCreatedAt: '2026-01-01T00:00:00Z',
            currentCreatedAt: null,
            matches,
          },
        },
      ],
    },
  }
  page.confirmRestore.value = true
  page.restore()
  expect(api.restore).toHaveBeenCalledWith('restore-job', detach, false)
  await vue.nextTick()
})
