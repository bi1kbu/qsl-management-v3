import { readFileSync } from 'node:fs'
import { ModuleKind, ScriptTarget, transpileModule } from 'typescript'
import { afterEach, expect, it, vi } from 'vitest'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import type { CallsignInstance } from './api'
import type { ApplicationSettings } from './application-settings-api'
import { writeFailure } from './request-failure'
import { useScopedRequest } from './use-scoped-request'

const defaults = (callsignId = 'station-a'): ApplicationSettings => ({
  callsignId,
  version: 4,
  eyeballEnabled: false,
  qslEnabled: false,
  publicQueryEnabled: true,
  maxEyeballDesigns: 2,
  verifyEmailEnabled: false,
  eyeballReviewMode: 'MANUAL',
  qslReviewMode: 'MANUAL',
  cooldownMinutes: 5,
  notifyStationOnAutoApproval: false,
  auditPending: false,
})
const source = readFileSync(new URL('./views/ApplicationSettings.vue', import.meta.url), 'utf8')
const script = compileScript(parse(source, { filename: 'ApplicationSettings.vue' }).descriptor, {
  id: 'settings',
})
const compiled = transpileModule(script.content, {
  compilerOptions: { module: ModuleKind.CommonJS, target: ScriptTarget.ES2022 },
}).outputText
interface State {
  form: vue.Ref<
    Omit<
      ApplicationSettings,
      'callsignId' | 'version' | 'auditPending' | 'maxEyeballDesigns' | 'cooldownMinutes'
    > & { maxEyeballDesigns: string; cooldownMinutes: string }
  >
  saved: ReturnType<typeof useScopedRequest<ApplicationSettings>>
  error: vue.Ref<string>
  success: vue.Ref<string>
  dirty: vue.ComputedRef<boolean>
  busy: vue.Ref<boolean>
  disabled: vue.ComputedRef<boolean>
  write: (retry: boolean) => Promise<void>
}
const dispose: (() => void)[] = []
afterEach(() => dispose.splice(0).forEach((stop) => stop()))
async function flush() {
  for (let i = 0; i < 5; i++) await vue.nextTick()
}
function setup(manage = true) {
  const instance = vue.reactive({
    callsignId: 'station-a',
    auditPending: false,
    permissions: { manageGrants: manage },
  }) as CallsignInstance
  const api = {
    get: vi.fn(async (id: string) => defaults(id)),
    save: vi.fn(async (id: string, input: object) => ({ ...defaults(id), ...input, version: 5 })),
    retry: vi.fn(async (id: string) => ({ ...defaults(id), version: 5 })),
  }
  const dependencies: Record<string, unknown> = {
    vue,
    '@halo-dev/components': { Dialog: { warning: vi.fn() }, Toast: { success: vi.fn() } },
    '../application-settings-api': { applicationSettingsApi: api },
    '../request-failure': { writeFailure },
    '../use-scoped-request': { useScopedRequest },
    '../use-unsaved-form': { useUnsavedForm: vi.fn() },
  }
  const exports = {} as { default: { setup: (props: object, context: object) => State } }
  new Function('require', 'exports', compiled)((name: string) => {
    if (name in dependencies) return dependencies[name]
    if (name.endsWith('.vue')) return { default: {} }
    throw new Error(`Unexpected dependency: ${name}`)
  }, exports)
  const scope = vue.effectScope()
  const emit = vi.fn()
  const state = scope.run(() => exports.default.setup({ instance }, { emit, expose() {} }))!
  dispose.push(() => scope.stop())
  return { state, api, instance, emit }
}

it('读取明确默认值，分别保存两类审批方式和本台通知选择', async () => {
  const { state, api } = setup()
  await flush()
  expect(state.form.value).toMatchObject({
    eyeballReviewMode: 'MANUAL',
    qslReviewMode: 'MANUAL',
    cooldownMinutes: '5',
    notifyStationOnAutoApproval: false,
  })
  expect(state.dirty.value).toBe(false)
  Object.assign(state.form.value, {
    eyeballEnabled: true,
    qslEnabled: true,
    eyeballReviewMode: 'AUTO_APPROVE',
    qslReviewMode: 'MANUAL',
    cooldownMinutes: '15',
    notifyStationOnAutoApproval: true,
  })
  await state.write(false)
  expect(api.save).toHaveBeenCalledWith(
    'station-a',
    expect.objectContaining({
      version: 4,
      eyeballReviewMode: 'AUTO_APPROVE',
      qslReviewMode: 'MANUAL',
      cooldownMinutes: 15,
      notifyStationOnAutoApproval: true,
    }),
  )
  expect(state.dirty.value).toBe(false)
  state.form.value.qslReviewMode = 'AUTO_APPROVE'
  state.form.value.eyeballReviewMode = 'MANUAL'
  await state.write(false)
  expect(api.save).toHaveBeenLastCalledWith(
    'station-a',
    expect.objectContaining({
      version: 5,
      eyeballReviewMode: 'MANUAL',
      qslReviewMode: 'AUTO_APPROVE',
    }),
  )
})

it.each(['0', '1440'])('接受冷却分钟边界 %s 并发送整数', async (value) => {
  const { state, api } = setup()
  await flush()
  state.form.value.cooldownMinutes = value
  await state.write(false)
  expect(api.save).toHaveBeenCalledWith(
    'station-a',
    expect.objectContaining({ cooldownMinutes: Number(value) }),
  )
})

it.each(['', '-1', '1441', '1.5', '1e2', 'abc', '9007199254740992'])(
  '无效冷却 %s 保留输入且不发送',
  async (value) => {
    const { state, api } = setup()
    await flush()
    state.form.value.cooldownMinutes = value
    await state.write(false)
    expect(state.form.value.cooldownMinutes).toBe(value)
    expect(state.error.value).toContain('0 至 1440')
    expect(api.save).not.toHaveBeenCalled()
  },
)

it('保存失败保留审批选择且不展示成功，审计待补时只允许补记', async () => {
  const { state, api } = setup()
  await flush()
  state.form.value.eyeballReviewMode = 'AUTO_APPROVE'
  api.save.mockRejectedValueOnce({
    isAxiosError: true,
    response: { status: 503, data: { message: '存储结果待核对' } },
  })
  await state.write(false)
  expect(state.form.value.eyeballReviewMode).toBe('AUTO_APPROVE')
  expect(state.success.value).toBe('')
  expect(state.error.value).toContain('待核对')
  state.saved.data.value = { ...defaults(), auditPending: true }
  await state.write(false)
  expect(api.save).toHaveBeenCalledTimes(1)
  await state.write(true)
  expect(api.retry).toHaveBeenCalledWith('station-a')
})

it('无管理权限不能读取或写入设置', async () => {
  const { state, api } = setup(false)
  await flush()
  await state.write(false)
  expect(api.get).not.toHaveBeenCalled()
  expect(api.save).not.toHaveBeenCalled()
})

it('切换实例后旧保存返回不能覆盖新实例的审批方式', async () => {
  const { state, api, instance } = setup()
  await flush()
  let finish!: (value: ApplicationSettings) => void
  api.save.mockImplementationOnce(
    () =>
      new Promise((resolve) => {
        finish = resolve
      }),
  )
  state.form.value.eyeballReviewMode = 'AUTO_APPROVE'
  const writing = state.write(false)
  instance.callsignId = 'station-b'
  await flush()
  finish({ ...defaults('station-a'), version: 5, eyeballReviewMode: 'AUTO_APPROVE' })
  await writing
  expect(state.saved.data.value?.callsignId).toBe('station-b')
  expect(state.form.value.eyeballReviewMode).toBe('MANUAL')
  expect(state.success.value).toBe('')
  expect(state.busy.value).toBe(false)
})

it('冷却设置明确两类共用分钟数、按类型分别计时', () => {
  expect(source).toContain(
    '两类申请使用相同的间隔分钟数，但按同一呼号、同一类型分别计时，互不影响。',
  )
})
