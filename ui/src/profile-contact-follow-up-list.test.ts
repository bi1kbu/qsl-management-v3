import { readFileSync } from 'node:fs'
import { ModuleKind, ScriptTarget, transpileModule } from 'typescript'
import { afterEach, expect, it, vi } from 'vitest'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import { referenceApi, type ProfileContactFollowUps } from './reference-api'
import { useBasicProfileContactBatch } from './use-basic-profile-contact-batch'

afterEach(() => vi.restoreAllMocks())

function setupList() {
  const filename = 'ProfileContactFollowUpList.vue'
  const source = readFileSync(new URL(`./components/${filename}`, import.meta.url), 'utf8')
  const script = compileScript(parse(source, { filename }).descriptor, { id: filename })
  const compiled = transpileModule(script.content, {
    compilerOptions: { module: ModuleKind.CommonJS, target: ScriptTarget.ES2022 },
  }).outputText
  const running = vue.ref(false)
  const saveBasicProfileContact = vi.spyOn(referenceApi, 'saveBasicProfileContact')
  const emit = vi.fn()
  const confirm = vi.fn<(options: { onConfirm: () => unknown }) => void>()
  const dependencies: Record<string, unknown> = {
    vue: { ...vue, useModel: () => running },
    '@halo-dev/components': { Dialog: { warning: confirm } },
    '../use-basic-profile-contact-batch': { useBasicProfileContactBatch },
  }
  const exports = {} as {
    default: {
      setup: (
        props: object,
        context: object,
      ) => {
        selectSubjects: (subjects: string[], checked: boolean) => void
        basicDisabled: vue.ComputedRef<boolean>
        confirmBasic: () => void
        closeComplete: () => void
        openComplete: (subjects?: string[]) => void
        completeSubjects: vue.Ref<string[] | undefined>
        followUpLabel: (item: ProfileContactFollowUps['items'][number]) => string
        qrzWarning: vue.Ref<boolean>
        selected: vue.Ref<string[]>
        pageSubjects: vue.ComputedRef<string[]>
        saved: vue.ComputedRef<number>
      }
    }
  }
  new Function('require', 'exports', compiled)((name: string) => {
    if (name.endsWith('.vue')) return { default: {} }
    if (!(name in dependencies)) throw new Error(`Unexpected dependency ${name}`)
    return dependencies[name]
  }, exports)
  const scope = vue.effectScope()
  const props = vue.reactive({
    data: undefined as ProfileContactFollowUps | undefined,
    qrzReady: false,
    qrzMethod: 'WEB' as 'WEB' | 'XML',
    webBatchIntervalSeconds: 5,
    editorBusy: false,
    draftDirty: false,
    scope: 'all',
  })
  const page = scope.run(() => exports.default.setup(props, { emit, expose() {} }))!
  return { page, props, running, saveBasicProfileContact, emit, confirm, scope }
}

it('确认后立即交还界面，批量基本建档逐条处理并在会话过期时暂停', async () => {
  const { page, props, running, saveBasicProfileContact, emit, confirm, scope } = setupList()
  saveBasicProfileContact
    .mockResolvedValueOnce({ status: 'CREATED', profileId: 'profile-1', email: 'ham@example.test' })
    .mockResolvedValueOnce({ status: 'WEB_SESSION_EXPIRED', profileId: null, email: null })
  vi.useFakeTimers()
  try {
    page.selectSubjects(['BI1ABC', 'BI1DEF'], true)
    page.selectSubjects(['BI1GHI'], true)
    page.selectSubjects(['BI1ABC'], false)
    page.selectSubjects(['BI1ABC'], true)
    expect(page.selected.value).toEqual(['BI1DEF', 'BI1GHI', 'BI1ABC'])
    expect(page.basicDisabled.value).toBe(false)
    page.confirmBasic()
    expect(page.qrzWarning.value).toBe(true)
    expect(confirm).not.toHaveBeenCalled()
    expect(saveBasicProfileContact).not.toHaveBeenCalled()

    props.qrzReady = true
    page.confirmBasic()
    expect(confirm).toHaveBeenCalledOnce()
    expect(saveBasicProfileContact).not.toHaveBeenCalled()
    const { onConfirm } = confirm.mock.calls[0]![0]
    expect(onConfirm()).toBeUndefined()
    expect(running.value).toBe(true)
    expect(page.basicDisabled.value).toBe(true)
    expect(saveBasicProfileContact.mock.calls).toEqual([['BI1DEF']])
    await vi.advanceTimersByTimeAsync(4999)
    expect(saveBasicProfileContact.mock.calls).toEqual([['BI1DEF']])
    await vi.advanceTimersByTimeAsync(1)
    expect(saveBasicProfileContact.mock.calls).toEqual([['BI1DEF'], ['BI1GHI']])
    expect(page.saved.value).toBe(1)
    expect(page.selected.value).toEqual(['BI1GHI', 'BI1ABC'])
    expect(emit.mock.calls).toEqual([['session-expired'], ['completed']])
    expect(running.value).toBe(false)
    expect(page.basicDisabled.value).toBe(false)

    props.scope = 'missing-profile'
    await vue.nextTick()
    expect(page.selected.value).toEqual([])
  } finally {
    scope.stop()
    vi.useRealTimers()
  }
})

it('当页全选跳过本次 QRZ 未找到或无邮箱的呼号，也可单独重查', async () => {
  const { page, props, saveBasicProfileContact, confirm, scope } = setupList()
  const notFound = 'BI1ABC'
  const noEmail = 'BI1DEF'
  const unchecked = 'BI1GHI'
  const items = [notFound, noEmail, unchecked].map((subject) => ({
    subject,
    profileId: null,
    deleted: false,
    missingEmail: true,
    missingAddress: true,
  }))
  props.data = { items, page: 1, size: 20, total: 3 }
  props.qrzReady = true
  props.webBatchIntervalSeconds = 0
  saveBasicProfileContact
    .mockResolvedValueOnce({ status: 'QRZ_NOT_FOUND', profileId: null, email: null })
    .mockResolvedValueOnce({
      status: 'NO_EMAIL',
      profileId: null,
      email: null,
      profile: {
        recipient: null,
        address: null,
        country: null,
        postalCode: null,
        phone: null,
        instructions: null,
        source: 'QRZ.COM',
        rawText: 'No mailing address provided',
        notices: [],
      },
    })
    .mockResolvedValue({ status: 'CREATED', profileId: 'profile-1', email: 'ham@example.test' })

  vi.useFakeTimers()
  try {
    page.selectSubjects([notFound, noEmail], true)
    page.confirmBasic()
    confirm.mock.lastCall![0].onConfirm()
    await vi.advanceTimersByTimeAsync(0)
    expect(page.selected.value).toEqual([])
    expect(saveBasicProfileContact.mock.calls).toEqual([[notFound], [noEmail]])

    props.data = { items: items.map((item) => ({ ...item })), page: 1, size: 20, total: 3 }
    props.scope = 'missing-profile'
    await vue.nextTick()
    page.selectSubjects(page.pageSubjects.value, true)
    expect(page.selected.value).toEqual([unchecked])
    page.confirmBasic()
    confirm.mock.lastCall![0].onConfirm()
    await vi.advanceTimersByTimeAsync(0)
    expect(saveBasicProfileContact.mock.calls).toEqual([[notFound], [noEmail], [unchecked]])

    page.selectSubjects([noEmail], true)
    page.confirmBasic()
    confirm.mock.lastCall![0].onConfirm()
    await vi.advanceTimersByTimeAsync(0)
    expect(saveBasicProfileContact).toHaveBeenLastCalledWith(noEmail)
  } finally {
    scope.stop()
    vi.useRealTimers()
  }
})

it('有地址无邮箱或已有邮箱缺地址都可选中完整建档，XML 渠道也可人工核对', async () => {
  const { page, props, saveBasicProfileContact, confirm, scope } = setupList()
  props.qrzReady = true
  props.webBatchIntervalSeconds = 0
  const item = {
    subject: 'BI1ABC',
    profileId: 'profile-1',
    deleted: false,
    missingEmail: false,
    missingAddress: true,
  }
  props.data = { items: [item], page: 1, size: 20, total: 1 }
  saveBasicProfileContact.mockResolvedValue({
    status: 'NO_EMAIL',
    profileId: null,
    email: null,
    profile: {
      recipient: null,
      address: 'Test Road',
      country: null,
      postalCode: null,
      phone: null,
      instructions: null,
      source: 'QRZ.COM',
      rawText: 'Operator\nTest Road',
      notices: [],
    },
  })
  vi.useFakeTimers()
  try {
    expect(page.followUpLabel(item)).toBe('缺少地址')
    page.selectSubjects(page.pageSubjects.value, true)
    page.confirmBasic()
    confirm.mock.lastCall![0].onConfirm()
    await vi.advanceTimersByTimeAsync(0)
    expect(page.pageSubjects.value).toEqual(['BI1ABC'])
    page.selectSubjects(page.pageSubjects.value, true)
    props.qrzMethod = 'XML'
    page.openComplete()
    expect(page.completeSubjects.value).toEqual(['BI1ABC'])
    page.closeComplete()
    page.selectSubjects(['BI1ABC'], true)
    props.qrzMethod = 'WEB'
    props.qrzReady = false
    page.openComplete()
    expect(page.completeSubjects.value).toEqual(['BI1ABC'])
    expect(saveBasicProfileContact).toHaveBeenCalledOnce()
  } finally {
    scope.stop()
    vi.useRealTimers()
  }
})
