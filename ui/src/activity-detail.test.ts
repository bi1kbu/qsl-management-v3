import { readFileSync } from 'node:fs'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import { ModuleKind, transpileModule } from 'typescript'
import { afterEach, expect, it, vi } from 'vitest'
import type { Activity, ActivityInput } from './activity-api'
import { copyContestPreset, emptyContestPreset } from './contest-preset-form'
import { verifiedAtUtc } from './reference-form'
import { writeFailure } from './request-failure'
import { createSubmission } from './submission'
import { useReferenceDetail } from './use-reference-detail'
import { useScopedRequest } from './use-scoped-request'

vi.mock('@halo-dev/components', () => ({ Toast: { success: vi.fn() } }))

const filename = 'ActivityDetail.vue'
const source = readFileSync(new URL(`./views/${filename}`, import.meta.url), 'utf8')
const descriptor = parse(source, { filename }).descriptor
const script = compileScript(descriptor, { id: filename })
const compiled = transpileModule(script.content, {
  compilerOptions: { module: ModuleKind.CommonJS },
}).outputText

interface PageSetup {
  load(): Promise<void>
  save(): Promise<void>
  form: vue.Ref<ActivityInput>
  suffixChoice: vue.WritableComputedRef<string>
  customSuffixMode: vue.Ref<boolean>
  dirty: vue.ComputedRef<boolean>
  disabled: vue.ComputedRef<boolean>
}

const scopes: vue.EffectScope[] = []
afterEach(() => {
  scopes.splice(0).forEach((scope) => scope.stop())
  vi.restoreAllMocks()
})

async function openActivity(
  options: {
    creating?: boolean
    suffix?: string | null
    startsAt?: string | null
    endsAt?: string | null
    canOperate?: boolean
    blocked?: boolean
  } = {},
) {
  const {
    creating = false,
    suffix = null,
    startsAt = null,
    endsAt = null,
    canOperate = true,
    blocked = false,
  } = options
  const activity: Activity = {
    id: 'activity-a',
    callsignId: 'radio-a',
    version: 7,
    name: '野外通联',
    description: null,
    startsAt,
    endsAt,
    callsignSuffix: suffix,
    candidates: { rigs: [], antennas: [], feedlines: [], powers: [], cities: [], gridsquares: [] },
    defaults: {
      rigs: null,
      antennas: null,
      feedlines: null,
      powers: null,
      cities: null,
      gridsquares: null,
    },
    defaultActivity: false,
    deleted: false,
    createdBy: 'manager',
    createdAt: '2026-11-26T00:00:00Z',
    updatedBy: 'manager',
    updatedAt: '2026-11-26T00:00:00Z',
    auditPending: false,
  }
  const api = {
    get: vi.fn().mockResolvedValue(activity),
    create: vi.fn().mockImplementation(async (_instance, input) => ({ ...activity, ...input })),
    update: vi.fn().mockImplementation(async (_instance, _id, input) => ({
      ...activity,
      ...input,
      version: 8,
    })),
  }
  const starter = {
    version: 1,
    fields: [{ name: '我方通联地点', adifKey: 'MY_CITY', type: 'TEXT' as const, required: false }],
  }
  const props = vue.reactive({
    instance: {
      callsignId: 'radio-a',
      callsign: 'BI1KBU',
      blocked,
      permissions: { p02Operate: canOperate, p02Manage: true, p02AuditRecovery: true },
    },
  })
  const router = { replace: vi.fn() }
  const modules: Record<string, unknown> = {
    vue,
    'vue-router': {
      useRoute: () => ({
        name: creating ? 'QslActivityCreate' : 'QslActivityDetail',
        params: { activityId: creating ? undefined : activity.id },
      }),
      useRouter: () => router,
    },
    '@halo-dev/components': { Dialog: {}, Toast: { success: vi.fn() } },
    '../activity-api': {
      activityApi: api,
      contestPresetApi: { starter: vi.fn().mockResolvedValue(starter) },
    },
    '../contest-preset-form': { copyContestPreset, emptyContestPreset },
    '../reference-form': { verifiedAtUtc },
    '../request-failure': { writeFailure },
    '../submission': { createSubmission },
    '../use-reference-detail': { useReferenceDetail },
    '../use-scoped-request': { useScopedRequest },
    '../use-unsaved-form': { useUnsavedForm: () => {} },
    '../time-display': {},
    '../use-time-display': { useTimeDisplay: () => ({ timeZone: vue.ref('UTC') }) },
  }
  const exports = {} as { default: { setup: (props: unknown, context: unknown) => PageSetup } }
  new Function('require', 'exports', compiled)((name: string) => {
    if (name.endsWith('.vue')) return { default: {} }
    if (!(name in modules)) throw new Error(`Unexpected activity dependency: ${name}`)
    return modules[name]
  }, exports)
  const scope = vue.effectScope()
  scopes.push(scope)
  const page = scope.run(() => exports.default.setup(props, { expose: () => {}, emit: vi.fn() }))!
  await page.load()
  await vue.nextTick()
  return { page, api, props, router }
}

it.each(['P', 'M', 'MM', 'AM', 'QRP'])('新建活动选择 %s 后只提交后缀', async (suffix) => {
  const { page, api } = await openActivity({ creating: true })
  expect(page.suffixChoice.value).toBe('')
  page.form.value.name = '新活动'
  page.suffixChoice.value = suffix

  await page.save()

  expect(api.create).toHaveBeenCalledOnce()
  expect(api.create).toHaveBeenCalledWith(
    'radio-a',
    expect.objectContaining({ name: '新活动', callsignSuffix: suffix }),
  )
})

it('选择无后缀会清空之前的选择并保存为 null', async () => {
  const { page, api } = await openActivity({ creating: true })
  page.form.value.name = '新活动'
  page.suffixChoice.value = 'P'
  page.suffixChoice.value = ''
  expect(page.form.value.callsignSuffix).toBe('')

  await page.save()

  expect(api.create).toHaveBeenCalledWith(
    'radio-a',
    expect.objectContaining({ callsignSuffix: null }),
  )
})

it('新建及保存后的活动表单都按分钟选择 UTC 起止时间', () => {
  const pickers = descriptor.template!.content.match(/<UtcDateTimePicker\b[^>]*\/>/g) ?? []
  expect(pickers).toHaveLength(2)
  for (const picker of pickers) {
    expect(picker).toMatch(/\sminute-precision\s/)
  }
})

it('两种新活动使用可独立修改的选填字段，移除后的空预设仍可保存', async () => {
  const { page, api } = await openActivity({ creating: true })
  expect(page.form.value.regularPreset?.fields).toMatchObject([
    { adifKey: 'MY_CITY', required: false },
  ])
  expect(page.form.value.contestPreset?.fields).toMatchObject([
    { adifKey: 'MY_CITY', required: false },
  ])
  page.form.value.regularPreset?.fields.splice(0)
  expect(page.form.value.contestPreset?.fields).toHaveLength(1)
  page.form.value.name = '最少字段'
  await page.save()
  expect(api.create).toHaveBeenCalledWith(
    'radio-a',
    expect.objectContaining({ regularPreset: { version: 1, fields: [] } }),
  )
})

it('仅改活动名称时，保存仍带上原有的 UTC 秒和小数秒', async () => {
  const startsAt = '2026-11-26T08:15:20.123456789Z'
  const endsAt = '2026-11-26T09:42:10.987Z'
  const { page, api } = await openActivity({ startsAt, endsAt })
  page.form.value.name = '更正活动名称'

  await page.save()

  expect(api.update).toHaveBeenCalledWith(
    'radio-a',
    'activity-a',
    expect.objectContaining({ name: '更正活动名称', startsAt, endsAt }),
  )
})

it('历史 /P 显示为常用选项，读取和保存均不自动改写后缀', async () => {
  const { page, api } = await openActivity({ suffix: '/P' })
  expect(page.suffixChoice.value).toBe('P')
  expect(page.customSuffixMode.value).toBe(false)
  expect(page.form.value.callsignSuffix).toBe('/P')
  expect(page.dirty.value).toBe(false)
  page.suffixChoice.value = 'P'
  expect(page.form.value.callsignSuffix).toBe('/P')
  expect(page.dirty.value).toBe(false)

  await page.save()

  expect(api.update).toHaveBeenCalledWith(
    'radio-a',
    'activity-a',
    expect.objectContaining({ callsignSuffix: '/P', version: 7 }),
  )
})

it('多段历史后缀回读为自定义且完整保存', async () => {
  const { page, api } = await openActivity({ suffix: '/P/QRP' })
  expect(page.suffixChoice.value).toBe('custom')
  expect(page.customSuffixMode.value).toBe(true)
  expect(page.form.value.callsignSuffix).toBe('/P/QRP')
  expect(page.dirty.value).toBe(false)

  await page.save()

  expect(api.update).toHaveBeenCalledWith(
    'radio-a',
    'activity-a',
    expect.objectContaining({ callsignSuffix: '/P/QRP' }),
  )
})

it('切换自定义保留当前后缀，输入常用值也不会提前隐藏文本框', async () => {
  const { page, api } = await openActivity({ suffix: '/M' })
  page.suffixChoice.value = 'custom'
  expect(page.form.value.callsignSuffix).toBe('/M')
  expect(page.dirty.value).toBe(false)

  page.form.value.callsignSuffix = 'P'
  expect(page.suffixChoice.value).toBe('custom')
  expect(page.customSuffixMode.value).toBe(true)

  await page.save()

  expect(api.update).toHaveBeenCalledWith(
    'radio-a',
    'activity-a',
    expect.objectContaining({ callsignSuffix: 'P' }),
  )
})

it.each([
  { canOperate: false, blocked: false },
  { canOperate: true, blocked: true },
])('只读状态 $canOperate/$blocked 禁用后缀选择并阻止保存', async (permissions) => {
  const { page, api } = await openActivity({ ...permissions, suffix: '/P' })
  expect(page.disabled.value).toBe(true)

  page.suffixChoice.value = 'M'
  expect(page.suffixChoice.value).toBe('P')
  expect(page.form.value.callsignSuffix).toBe('/P')
  await page.save()

  expect(api.create).not.toHaveBeenCalled()
  expect(api.update).not.toHaveBeenCalled()
})

it('呼号显示在常规 FormKit 下拉之前，后缀不再使用 datalist', () => {
  const template = descriptor.template!.content
  const dropdown = template.match(/<FormKit\b[^>]*v-model="suffixChoice"[^>]*\/>/)?.[0]
  expect(dropdown).toBeDefined()
  expect(dropdown).toContain('type="select"')
  expect(dropdown).toContain(':options="suffixOptions"')
  expect(dropdown).toContain(':disabled="disabled"')
  expect(template).not.toMatch(/<datalist\b/)
  const callsignPosition = template.search(/\{\{\s*instance\.callsign\s*\}\}/)
  expect(callsignPosition).toBeGreaterThanOrEqual(0)
  expect(callsignPosition).toBeLessThan(template.indexOf(dropdown!))
})
