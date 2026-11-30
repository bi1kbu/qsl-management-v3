import { readFileSync } from 'node:fs'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import { ModuleKind, transpileModule } from 'typescript'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import type { Qso } from './api'
import type {
  EqslLayout,
  EqslTemplate,
  EqslTemplateOptions,
  EqslTemplateInput,
  EqslTemplateDraft,
} from './eqsl-template-api'
import { writeFailure } from './request-failure'
import { createSubmission } from './submission'
import { commandMustKeepOriginal } from './received-card-api'
import { useScopedRequest } from './use-scoped-request'
import { useEqslPreview } from './use-eqsl-preview'
import { useEqslTemplateJson } from './use-eqsl-template-json'

const filename = 'EqslTemplateEditor.vue'
const source = readFileSync(new URL(`./views/${filename}`, import.meta.url), 'utf8')
const script = compileScript(parse(source, { filename }).descriptor, { id: filename })
const compiled = transpileModule(script.content, {
  compilerOptions: { module: ModuleKind.CommonJS },
}).outputText
interface PageSetup {
  load(): Promise<void>
  addBox(): void
  changeAlignment(value: {
    alignment: 'LEFT' | 'CENTER' | 'RIGHT'
    verticalAlignment: 'TOP' | 'MIDDLE' | 'BOTTOM'
  }): void
  chooseQso(qso: Qso): void
  save(): Promise<void>
  confirmJson(): Promise<void>
  json: ReturnType<typeof useEqslTemplateJson<EqslTemplateDraft>>
  name: vue.Ref<string>
  backgroundUrl: vue.Ref<string>
  layout: vue.Ref<EqslLayout>
  dirty: vue.Ref<boolean>
  readOnly: vue.Ref<boolean>
  ready: vue.Ref<boolean>
  pendingCreate: vue.Ref<(EqslTemplateInput & { requestId: string }) | undefined>
  selectedQso: vue.Ref<Qso | undefined>
  options: ReturnType<typeof useScopedRequest<EqslTemplateOptions>>
  fontOptions: vue.ComputedRef<{ value: string; label: string }[]>
  preview: ReturnType<typeof useEqslPreview>
}
const scopes: vue.EffectScope[] = []
const settle = async () => {
  await vue.nextTick()
  await Promise.resolve()
  await vue.nextTick()
}
beforeEach(() => {
  vi.useFakeTimers()
  vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:actual-qso')
  vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => {})
})
afterEach(() => {
  scopes.splice(0).forEach((scope) => scope.stop())
  vi.restoreAllMocks()
  vi.useRealTimers()
})

async function openEditor(
  canPreview = true,
  creating = false,
  elements: EqslLayout['elements'] = [],
) {
  const template: EqslTemplate = {
    id: 'template-a',
    callsignId: 'radio-a',
    version: 7,
    businessRevision: 'business-a',
    name: '原模板',
    enabled: true,
    layout: { width: 1200, height: 800, backgroundFit: 'COVER', elements },
    image: {
      attachmentName: 'image-a',
      path: 'synthetic.png',
      url: '/synthetic.png',
      unavailableReason: null,
    },
    createdBy: 'manager',
    createdAt: '2026-11-23T00:00:00Z',
    updatedBy: 'manager',
    updatedAt: '2026-11-23T00:00:00Z',
    auditPending: false,
  }
  const api = {
    create: vi.fn().mockImplementation(async (_instance, input) => ({ ...template, ...input })),
    get: vi.fn().mockResolvedValue(template),
    options: vi.fn().mockResolvedValue({
      canPreview,
      fonts: [
        { id: 'noto-sans-sc', label: 'Noto 中文黑体', family: 'Noto Sans SC' },
        { id: 'noto-serif-sc', label: 'Noto 中文宋体', family: 'Noto Serif SC' },
        {
          id: 'noto-sans-mono-cjk-sc',
          label: 'Noto 中文等宽黑体',
          family: 'Noto Sans Mono CJK SC',
        },
        {
          id: 'harmonyos-sans-sc',
          label: 'HarmonyOS Sans SC（鸿蒙黑体）',
          family: 'HarmonyOS Sans SC',
        },
      ],
      fields: [],
      limits: {
        maxDimension: 4096,
        maxPixels: 16777216,
        maxTextBoxes: 32,
        maxTextLength: 2000,
        maxTotalTextLength: 20000,
        maxFontSize: 400,
      },
    }),
    preview: vi.fn().mockResolvedValue(new Blob(['synthetic-png'], { type: 'image/png' })),
    validateJson: vi.fn(),
    update: vi.fn().mockImplementation(async (_instance, _id, input) => ({
      ...template,
      ...input,
      version: 8,
      businessRevision: 'business-b',
    })),
  }
  const props = vue.reactive({
    instance: {
      callsignId: 'radio-a',
      blocked: false,
      permissions: { p03Operate: true, p03Manage: true },
    },
  })
  const router = { replace: vi.fn() }
  const emit = vi.fn()
  const modules: Record<string, unknown> = {
    vue: { ...vue, onMounted: () => {} },
    'vue-router': {
      useRoute: () => ({ params: { templateId: creating ? undefined : 'template-a' } }),
      useRouter: () => router,
    },
    '@halo-dev/components': { Dialog: {} },
    '@halo-dev/ui-shared': { utils: {} },
    '../api': { writeFailure },
    '../eqsl-template-api': { eqslTemplateApi: api },
    '../use-scoped-request': { useScopedRequest },
    '../use-unsaved-form': { useUnsavedForm: () => {} },
    '../use-eqsl-preview': { useEqslPreview },
    '../use-eqsl-template-json': { useEqslTemplateJson },
    '../submission': { createSubmission },
    '../received-card-api': { commandMustKeepOriginal },
    '../time-display': {},
    '../use-time-display': { useTimeDisplay: () => ({ timeZone: vue.ref('UTC') }) },
  }
  const exports = {} as { default: { setup: (props: unknown, context: unknown) => PageSetup } }
  new Function('require', 'exports', compiled)((name: string) => {
    if (name.endsWith('.vue')) return { default: {} }
    if (!(name in modules)) throw new Error(`Unexpected editor dependency: ${name}`)
    return modules[name]
  }, exports)
  const scope = vue.effectScope()
  scopes.push(scope)
  const page = scope.run(() => exports.default.setup(props, { expose: () => {}, emit }))!
  await page.load()
  await settle()
  return { page, api, props, router, emit }
}

it('无预览权限不发请求，失权同步清除图片和已选通联', async () => {
  const { page, api } = await openEditor(false)
  page.chooseQso({ qsoId: 'qso-a' } as Qso)
  await settle()
  vi.advanceTimersByTime(500)
  expect(api.preview).not.toHaveBeenCalled()
  page.options.data.value = { ...page.options.data.value!, canPreview: true }
  page.chooseQso({ qsoId: 'qso-a' } as Qso)
  await settle()
  vi.advanceTimersByTime(300)
  await settle()
  expect(page.preview.url.value).toBe('blob:actual-qso')
  page.options.data.value = { ...page.options.data.value!, canPreview: false }
  expect(page.preview.url.value).toBe('')
  expect(page.selectedQso.value).toBeUndefined()
  expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:actual-qso')
})

it('封锁后的续办用户可读取模板但不请求编辑选项与通联预览', async () => {
  const { page, api, props } = await openEditor()
  api.options.mockClear()
  props.instance.blocked = true
  Object.assign(props.instance.permissions, {
    p03Operate: false,
    p03Manage: false,
    canContinueCards: true,
  })
  await page.load()
  expect(page.ready.value).toBe(true)
  expect(page.readOnly.value).toBe(true)
  expect(api.options).not.toHaveBeenCalled()
  expect(page.options.data.value).toBeUndefined()
  expect(page.selectedQso.value).toBeUndefined()
})

const httpFailure = (status: number) => ({
  isAxiosError: true,
  response: { status, data: { message: `HTTP ${status}` } },
})

it.each([new Error('response lost'), httpFailure(503)])(
  '创建结果未知时冻结完整命令，后续403也不丢失原请求：%s',
  async (failure) => {
    const { page, api, router, emit } = await openEditor(true, true)
    page.name.value = '原新建模板'
    api.create.mockRejectedValueOnce(failure)
    await page.save()
    const first = api.create.mock.calls[0]?.[1]
    expect(page.readOnly.value).toBe(true)
    expect(page.pendingCreate.value).toEqual(first)
    expect(page.dirty.value).toBe(true)
    // Even an unexpected external mutation cannot change the retry payload.
    page.name.value = '不应另建的模板'
    page.layout.value.width = 1800
    api.create.mockRejectedValueOnce(httpFailure(403))
    await page.save()
    expect(page.pendingCreate.value).toEqual(first)
    expect(emit).not.toHaveBeenCalledWith('access-denied', expect.anything())
    await page.save()
    expect(api.create.mock.calls.map((call) => call[1])).toEqual([first, first, first])
    expect(page.pendingCreate?.value).toBeUndefined()
    expect(page.dirty.value).toBe(false)
    expect(router.replace).toHaveBeenCalledWith(
      expect.objectContaining({
        name: 'QslEqslTemplateEdit',
        params: { templateId: 'template-a' },
      }),
    )
  },
)

it('首次400确定未写入时解除创建命令，允许修正后发送新内容', async () => {
  const { page, api } = await openEditor(true, true)
  page.name.value = '尚不完整'
  api.create.mockRejectedValueOnce(httpFailure(400))
  await page.save()
  const first = api.create.mock.calls[0]?.[1]
  expect(page.pendingCreate?.value).toBeUndefined()
  expect(page.readOnly.value).toBe(false)
  page.name.value = '已修正模板'
  await page.save()
  expect(api.create.mock.calls[1]?.[1].name).toBe('已修正模板')
  expect(api.create.mock.calls[1]?.[1].requestId).not.toBe(first.requestId)
})

it('保存使用当前模板的双版本和独立排版副本，成功后未保存状态清零', async () => {
  const { page, api } = await openEditor()
  page.name.value = '新模板名'
  page.layout.value.width = 1600
  await page.save()
  expect(api.update).toHaveBeenCalledWith(
    'radio-a',
    'template-a',
    expect.objectContaining({
      name: '新模板名',
      version: 7,
      businessRevision: 'business-a',
      imageAttachmentName: 'image-a',
      layout: expect.objectContaining({ width: 1600 }),
    }),
  )
  expect(page.dirty.value).toBe(false)
  page.layout.value.width = 1800
  expect(api.update.mock.calls[0]?.[2].layout.width).toBe(1600)
  expect(page.dirty.value).toBe(true)
})

it('画布编辑实时更新 JSON，失败的 JSON 不修改排版，核验后再同步并单独保存', async () => {
  const { page, api } = await openEditor()
  page.name.value = '画布改名'
  page.layout.value.width = 1400
  expect(JSON.parse(page.json.text.value)).toMatchObject({
    name: '画布改名',
    imageAttachmentName: 'image-a',
    layout: { width: 1400 },
  })
  page.json.text.value = '{'
  api.validateJson.mockRejectedValueOnce({
    isAxiosError: true,
    response: { status: 400, data: { message: '模板 JSON 格式无效' } },
  })
  await page.confirmJson()
  expect(page.layout.value.width).toBe(1400)
  expect(page.json.text.value).toBe('{')
  expect(page.json.failure.value?.message).toBe('模板 JSON 格式无效')
  await page.save()
  expect(api.update).not.toHaveBeenCalled()

  const layout: EqslLayout = JSON.parse(JSON.stringify({ ...page.layout.value, width: 900 }))
  const next = { name: 'JSON 卡图', enabled: false, layout }
  const image = { attachmentName: 'image-b', url: '/upload/b.png' }
  page.json.text.value = JSON.stringify({ ...next, imageAttachmentName: image.attachmentName })
  api.validateJson.mockResolvedValueOnce({ ...next, image, imageIgnored: false })
  await page.confirmJson()
  expect(api.validateJson).toHaveBeenLastCalledWith('radio-a', expect.any(String), 'template-a')
  expect(page.name.value).toBe('JSON 卡图')
  expect(page.layout.value.width).toBe(900)
  expect(page.backgroundUrl.value).toBe(image.url)
  expect(page.json.dirty.value).toBe(false)
  expect(page.json.applied.value).toBe(true)
  expect(api.update).not.toHaveBeenCalled()
  await page.save()
  expect(api.update).toHaveBeenCalledWith(
    'radio-a',
    'template-a',
    expect.objectContaining({ name: 'JSON 卡图', imageAttachmentName: 'image-b', enabled: false }),
  )
})

it('JSON 跳过不可用底图时保留当前底图，显式清空时移除底图', async () => {
  const { page, api } = await openEditor()
  const current: EqslTemplateInput = JSON.parse(page.json.text.value)
  const next = {
    name: current.name,
    enabled: current.enabled,
    layout: { ...current.layout, width: 960 },
  }
  page.json.text.value = JSON.stringify({ ...next, imageAttachmentName: 'missing-attachment' })
  api.validateJson.mockResolvedValueOnce({ ...next, image: null, imageIgnored: true })
  await page.confirmJson()
  expect(page.layout.value.width).toBe(960)
  expect(page.backgroundUrl.value).toBe('/synthetic.png')
  expect(JSON.parse(page.json.text.value).imageAttachmentName).toBe('image-a')
  page.json.text.value = page.json.text.value
  expect(page.json.applied.value).toBe(true)

  page.json.text.value = JSON.stringify({ ...next, imageAttachmentName: null })
  api.validateJson.mockResolvedValueOnce({ ...next, image: null, imageIgnored: false })
  await page.confirmJson()
  expect(page.backgroundUrl.value).toBe('')
  expect(JSON.parse(page.json.text.value).imageAttachmentName).toBeNull()
})

it('新文本框默认左上，九宫格变化同时进入实际预览和保存内容', async () => {
  const { page, api } = await openEditor()
  page.addBox()
  const box = page.layout.value.elements[0]!
  expect(box).toMatchObject({ alignment: 'LEFT', verticalAlignment: 'TOP' })
  const geometry = { x: box.x, y: box.y, width: box.width, height: box.height }
  page.chooseQso({ qsoId: 'qso-a' } as Qso)
  page.changeAlignment({ alignment: 'RIGHT', verticalAlignment: 'BOTTOM' })
  await settle()
  vi.advanceTimersByTime(300)
  await settle()
  expect(api.preview.mock.calls.at(-1)?.[1].layout.elements[0]).toMatchObject({
    ...geometry,
    alignment: 'RIGHT',
    verticalAlignment: 'BOTTOM',
  })
  await page.save()
  expect(api.update.mock.calls[0]?.[2].layout.elements[0]).toMatchObject({
    ...geometry,
    alignment: 'RIGHT',
    verticalAlignment: 'BOTTOM',
  })
  expect(page.dirty.value).toBe(false)
})

it('读取旧模板不补垂直字段或产生未保存状态，只读时不能变更对齐', async () => {
  const legacyBox: EqslLayout['elements'][number] = {
    id: 'legacy-box',
    content: '旧模板',
    x: 0,
    y: 0,
    width: 500,
    height: 100,
    fontId: 'noto-sans-sc',
    fontSize: 32,
    color: '#000000',
    bold: false,
    italic: false,
    alignment: 'CENTER',
  }
  const { page, api, props } = await openEditor(true, false, [legacyBox])
  expect(page.dirty.value).toBe(false)
  expect(page.layout.value.elements[0]).toEqual(legacyBox)
  props.instance.permissions.p03Manage = false
  page.changeAlignment({ alignment: 'LEFT', verticalAlignment: 'MIDDLE' })
  expect(page.layout.value.elements[0]).toEqual(legacyBox)
  expect(page.dirty.value).toBe(false)
  props.instance.permissions.p03Manage = true
  page.name.value = '只改模板名称'
  await page.save()
  expect(api.update.mock.calls[0]?.[2].layout.elements[0]).toEqual(legacyBox)
})

it.each([
  ['noto-sans-mono-cjk-sc', 'Noto 中文等宽黑体'],
  ['harmonyos-sans-sc', 'HarmonyOS Sans SC（鸿蒙黑体）'],
])('可选新字体 %s，预览、保存与重新读取保留选择且默认项不变', async (fontId, label) => {
  const { page, api } = await openEditor()
  expect(page.fontOptions.value).toContainEqual({ value: fontId, label })
  page.addBox()
  const box = page.layout.value.elements[0]!
  expect(box.fontId).toBe('noto-sans-sc')
  box.fontId = fontId
  page.chooseQso({ qsoId: 'qso-a' } as Qso)
  await settle()
  vi.advanceTimersByTime(300)
  await settle()
  expect(api.preview.mock.calls.at(-1)?.[1].layout.elements[0].fontId).toBe(fontId)
  await page.save()
  expect(api.update.mock.calls[0]?.[2].layout.elements[0].fontId).toBe(fontId)
  api.get.mockResolvedValueOnce(await api.update.mock.results[0]!.value)
  await page.load()
  expect(page.layout.value.elements[0]?.fontId).toBe(fontId)
  expect(page.dirty.value).toBe(false)
})
