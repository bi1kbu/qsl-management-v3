import { readFileSync } from 'node:fs'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import { ModuleKind, transpileModule } from 'typescript'
import { afterEach, expect, it, vi } from 'vitest'
import type { Qso } from './api'
import type { EqslMailTemplateInput, EqslMailPreview } from './eqsl-mail-template-api'
import type { EqslQrzInput, EqslQrzSettings } from './eqsl-qrz-api'
import { writeFailure } from './request-failure'
import { createSubmission } from './submission'
import { commandMustKeepOriginal } from './received-card-api'
import { useScopedRequest } from './use-scoped-request'
import { useEqslTemplateJson } from './use-eqsl-template-json'

const scopes: vue.EffectScope[] = []
afterEach(() => scopes.splice(0).forEach((scope) => scope.stop()))
const settle = async () => {
  await vue.nextTick()
  await Promise.resolve()
  await vue.nextTick()
}
const httpFailure = (status: number) => ({
  isAxiosError: true,
  response: { status, data: { message: `HTTP ${status}` } },
})

function setup<T>(filename: string, modules: Record<string, unknown>) {
  const source = readFileSync(new URL(`./views/${filename}`, import.meta.url), 'utf8')
  const script = compileScript(parse(source, { filename }).descriptor, { id: filename })
  const compiled = transpileModule(script.content, {
    compilerOptions: { module: ModuleKind.CommonJS },
  }).outputText
  const props = vue.reactive({
    instance: {
      callsignId: 'radio-a',
      blocked: false,
      permissions: { p03Operate: true, p03Manage: true },
    },
  })
  const emit = vi.fn()
  const dialog = vi.fn<(input: { onConfirm: () => void }) => void>()
  const dependencies: Record<string, unknown> = {
    vue: { ...vue, onMounted: () => {} },
    '@halo-dev/components': { Dialog: { warning: dialog } },
    '../api': { writeFailure },
    '../use-scoped-request': { useScopedRequest },
    '../use-eqsl-template-json': { useEqslTemplateJson },
    '../use-unsaved-form': { useUnsavedForm: () => {} },
    '../submission': { createSubmission },
    '../received-card-api': { commandMustKeepOriginal },
    '../time-display': {},
    '../use-time-display': { useTimeDisplay: () => ({ timeZone: vue.ref('UTC') }) },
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
  return { page, props, emit, dialog }
}

interface MailPage {
  ready: vue.Ref<boolean>
  load(): Promise<void>
  save(): Promise<void>
  confirmJson(): Promise<void>
  json: ReturnType<typeof useEqslTemplateJson<EqslMailTemplateInput>>
  renderPreview(): Promise<void>
  chooseQso(qso: Qso): void
  form: vue.Ref<EqslMailTemplateInput>
  pendingCreate: vue.Ref<(EqslMailTemplateInput & { requestId: string }) | undefined>
  readOnly: vue.Ref<boolean>
  preview: ReturnType<typeof useScopedRequest<EqslMailPreview>>
}
async function mailPage() {
  const api = {
    create: vi.fn().mockImplementation(async (_id, input) => ({
      ...input,
      id: 'mail-a',
      callsignId: 'radio-a',
      version: 1,
      businessRevision: 'rev-a',
      auditPending: false,
    })),
    preview: vi.fn(),
    validateJson: vi.fn(),
  }
  const router = { replace: vi.fn() }
  const result = setup<MailPage>('EqslMailTemplateEditor.vue', {
    'vue-router': { useRoute: () => ({ params: {} }), useRouter: () => router },
    '../eqsl-mail-template-api': { eqslMailTemplateApi: api },
    '../eqsl-template-api': {
      eqslTemplateApi: { options: vi.fn().mockResolvedValue({ canPreview: true, fields: [] }) },
    },
  })
  await result.page.load()
  result.page.form.value = { name: '测试邮件', enabled: true, subject: 'QSL {{call}}', body: '' }
  return { ...result, api, router }
}

it('邮件正文和变量双向同步，打开 JSON 后手动草稿仍需核验确认', async () => {
  const { page, api } = await mailPage()
  page.form.value.body = '首行\n{{call}}'
  expect(JSON.parse(page.json.text.value).body).toBe('首行\n{{call}}')
  const next = { name: 'JSON 模板', enabled: false, subject: '您好 {{call}}', body: '二行\n' }
  const draft = JSON.stringify(next)
  page.json.text.value = draft
  page.form.value.name = '并行编辑的名称'
  expect(page.json.text.value).toBe(draft)
  api.validateJson.mockResolvedValueOnce(next)
  await page.confirmJson()
  expect(api.validateJson).toHaveBeenCalledWith('radio-a', draft)
  expect(page.form.value).toEqual(next)
  expect(JSON.parse(page.json.text.value)).toEqual(next)
  expect(api.create).not.toHaveBeenCalled()
})

it('封锁后的邮件模板只读详情不请求受限options', async () => {
  const options = vi.fn()
  const { page, props } = setup<MailPage>('EqslMailTemplateEditor.vue', {
    'vue-router': { useRoute: () => ({ params: { templateId: 'mail-a' } }), useRouter: () => ({}) },
    '../eqsl-mail-template-api': {
      eqslMailTemplateApi: {
        get: vi.fn().mockResolvedValue({
          id: 'mail-a',
          name: '测试模板',
          enabled: true,
          subject: '测试标题',
          body: '',
        }),
      },
    },
    '../eqsl-template-api': { eqslTemplateApi: { options } },
  })
  props.instance.blocked = true
  Object.assign(props.instance.permissions, {
    p03Operate: false,
    p03Manage: false,
    canContinueCards: true,
  })
  await page.load()
  expect(page.ready.value).toBe(true)
  expect(page.readOnly.value).toBe(true)
  expect(options).not.toHaveBeenCalled()
})

it('邮件模板未知创建冻结原请求，后续拒绝也不另发新请求', async () => {
  const { page, api, emit } = await mailPage()
  api.create.mockRejectedValueOnce(httpFailure(503))
  await page.save()
  const original = api.create.mock.calls[0]![1]
  expect(page.readOnly.value).toBe(true)
  page.form.value.subject = '不能生成新命令'
  api.create.mockRejectedValueOnce(httpFailure(403))
  await page.save()
  expect(emit).not.toHaveBeenCalled()
  await page.save()
  expect(api.create.mock.calls.map((call) => call[1])).toEqual([original, original, original])
  expect(page.pendingCreate.value).toBeUndefined()
})

it('邮件模板确定未写入的400保留可编辑输入', async () => {
  const { page, api } = await mailPage()
  api.create.mockRejectedValueOnce(httpFailure(400))
  await page.save()
  expect(page.readOnly.value).toBe(false)
  expect(page.pendingCreate.value).toBeUndefined()
  expect(page.form.value.body).toBe('')
})

it('邮件预览不能由修改前的迟到响应覆盖，失权立即清除', async () => {
  const { page, api, props } = await mailPage()
  let finish!: (value: EqslMailPreview) => void
  api.preview.mockImplementationOnce(
    () =>
      new Promise((resolve) => {
        finish = resolve
      }),
  )
  page.chooseQso({ qsoId: 'qso-a' } as Qso)
  const pending = page.renderPreview()
  page.form.value.subject = '新标题'
  finish({ subject: '旧标题', body: '', missingFields: [] })
  await pending
  expect(page.preview.data.value).toBeUndefined()
  api.preview.mockResolvedValue({ subject: '新标题', body: '', missingFields: [] })
  await page.renderPreview()
  expect(page.preview.data.value?.subject).toBe('新标题')
  props.instance.permissions.p03Operate = false
  props.instance.permissions.p03Manage = false
  expect(page.preview.data.value).toBeUndefined()
})

interface QrzPage {
  read(): Promise<void>
  write(): Promise<void>
  resumeEditing(): void
  form: vue.Ref<{
    method: 'XML' | 'WEB'
    xmlAction: 'KEEP' | 'REPLACE' | 'CLEAR'
    username: string
    password: string
  }>
  uncertain: vue.Ref<boolean>
  disabled: vue.Ref<boolean>
  editingXml: vue.ComputedRef<boolean>
}
async function qrzPage() {
  const current: EqslQrzSettings = {
    version: 3,
    businessRevision: 'rev-a',
    method: 'XML',
    xmlConfigured: true,
    xmlUsername: 'synthetic-user',
    updatedBy: 'manager',
    updatedAt: '2026-11-24T00:00:00Z',
    auditPending: false,
  }
  const api = {
    get: vi.fn().mockResolvedValue(current),
    update: vi.fn().mockImplementation(async (input: EqslQrzInput) => ({
      ...current,
      method: input.method,
      version: 4,
      businessRevision: 'rev-b',
    })),
  }
  const result = setup<QrzPage>('EqslQrzSettings.vue', { '../eqsl-qrz-api': { eqslQrzApi: api } })
  await result.page.read()
  return { ...result, api }
}

it('QRZ保留与清除不附秘密字段，替换密码保留原始空格且成功清空输入', async () => {
  const { page, api } = await qrzPage()
  page.form.value.method = 'WEB'
  page.form.value.password = '不应发送'
  await page.write()
  expect(api.update.mock.calls[0]![0]).toMatchObject({
    xml: { action: 'KEEP' },
  })
  expect(Object.keys(api.update.mock.calls[0]![0].xml)).toEqual(['action'])
  page.form.value.method = 'XML'
  page.form.value.xmlAction = 'REPLACE'
  await settle()
  page.form.value.username = 'synthetic-user'
  page.form.value.password = ' synthetic-password '
  await page.write()
  expect(api.update.mock.calls[1]![0].xml).toEqual({
    action: 'REPLACE',
    username: 'synthetic-user',
    password: ' synthetic-password ',
  })
  expect(page.form.value.password).toBe('')
  page.form.value.xmlAction = 'CLEAR'
  await page.write()
  expect(api.update.mock.calls[2]![0].xml).toEqual({ action: 'CLEAR' })
})

it('切到网页读取时放弃 XML 凭据草稿，保存时保留已配置的凭据', async () => {
  const { page, api } = await qrzPage()
  page.form.value.xmlAction = 'REPLACE'
  page.form.value.username = 'synthetic-user'
  page.form.value.password = 'synthetic-password'
  page.form.value.method = 'WEB'

  expect(page.editingXml.value).toBe(false)
  expect(page.form.value).toEqual({ method: 'WEB', xmlAction: 'KEEP', username: '', password: '' })
  await page.write()
  expect(api.update).toHaveBeenCalledWith({
    version: 3,
    businessRevision: 'rev-a',
    method: 'WEB',
    xml: { action: 'KEEP' },
  })

  page.form.value.method = 'XML'
  expect(page.editingXml.value).toBe(true)
  expect(page.form.value.xmlAction).toBe('KEEP')
  expect(page.form.value.password).toBe('')
})

it('全站 QRZ 设置被拒绝时清除当前密码', async () => {
  const { page, api } = await qrzPage()
  page.form.value.xmlAction = 'REPLACE'
  await settle()
  page.form.value.password = 'synthetic-password'
  api.update.mockRejectedValueOnce(httpFailure(403))
  await page.write()
  expect(page.form.value.password).toBe('')
})

it('QRZ未知写入冻结，回读不会自动认定秘密已保存或重发', async () => {
  const { page, api, dialog } = await qrzPage()
  page.form.value.xmlAction = 'REPLACE'
  await settle()
  page.form.value.username = 'synthetic-user'
  page.form.value.password = 'synthetic-password'
  api.update.mockRejectedValueOnce(new Error('response lost'))
  await page.write()
  expect(page.disabled.value).toBe(true)
  await page.write()
  expect(api.update).toHaveBeenCalledTimes(1)
  await page.read()
  expect(page.uncertain.value).toBe(true)
  page.resumeEditing()
  dialog.mock.calls[0]![0].onConfirm()
  expect(page.uncertain.value).toBe(false)
  expect(page.form.value.password).toBe('')
  expect(page.form.value.xmlAction).toBe('KEEP')
  expect(api.update).toHaveBeenCalledTimes(1)
})
