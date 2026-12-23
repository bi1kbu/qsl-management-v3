import { readFileSync } from 'node:fs'
import { axiosInstance } from '@halo-dev/api-client'
import { ModuleKind, ScriptTarget, transpileModule } from 'typescript'
import { afterEach, expect, it, vi } from 'vitest'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import { printFileApi } from './print-file-api'
import * as printFiles from './print-files'
import { requestFailure } from './request-failure'
import { createSubmission } from './submission'
import { useScopedRequest } from './use-scoped-request'

vi.mock('@halo-dev/api-client', () => ({
  axiosInstance: { get: vi.fn(), post: vi.fn(), put: vi.fn() },
}))
const get = vi.mocked(axiosInstance.get)
const post = vi.mocked(axiosInstance.post)
const put = vi.mocked(axiosInstance.put)
const filename = 'PrintFileList.vue'
const source = readFileSync(new URL(`./components/${filename}`, import.meta.url), 'utf8')
const script = compileScript(parse(source, { filename }).descriptor, { id: filename })
const compiled = transpileModule(script.content, {
  compilerOptions: { module: ModuleKind.CommonJS, target: ScriptTarget.ES2022 },
}).outputText
const base = '/apis/console.api.qsl.halo.run/v1alpha1/print-instances/radio%2Fa/printer-profiles'
const item = {
  id: 'config',
  callsignId: 'radio/a',
  name: 'LQ',
  version: 7,
  formatVersion: 2,
  auditPending: false,
  deleted: false,
}
const content = {
  format: 'qsl-print-printer-profile',
  version: 2,
  backend: 'qt-native',
  media: { widthMm: 125, heightMm: 175 },
  calibration: { validatedAt: '2026-12-19T00:00:00Z', measuredPaperRectMm: { width: 122 } },
  driverSnapshot: { dpiX: 300 },
}
const file = new File(
  [
    JSON.stringify({
      ...content,
      printer: { driverName: 'LQ', queueName: '个人队列' },
      name: '个人备注',
    }),
  ],
  '本机文件.printer.json',
)
const scopes: vue.EffectScope[] = []
afterEach(() => {
  scopes.splice(0).forEach((scope) => scope.stop())
  vi.resetAllMocks()
})

async function open(canDelete = false, blocked = false) {
  const saveFile = vi.fn()
  const emit = vi.fn()
  const toast = { success: vi.fn(), warning: vi.fn() }
  const modules: Record<string, unknown> = {
    vue: { ...vue, onMounted: () => {} },
    '@halo-dev/components': {
      Dialog: { warning: (options: { onConfirm(): unknown }) => options.onConfirm() },
      Toast: toast,
    },
    '../print-file-api': { printFileApi },
    '../print-binding-api': {},
    '../print-bindings': {},
    '../print-files': printFiles,
    '../request-failure': { requestFailure },
    '../save-download': { saveFile },
    '../submission': { createSubmission },
    '../time-display': {},
    '../use-scoped-request': { useScopedRequest },
    '../use-time-display': { useTimeDisplay: () => ({ timeZone: vue.ref('UTC') }) },
    '../use-unsaved-form': { useUnsavedForm: () => {} },
    './ListCardHeader.vue': {},
    './PrintTemplateBindings.vue': {},
    './RequestState.vue': {},
  }
  type Setup = {
    load(): Promise<void>
    readFile(event: unknown): Promise<void>
    chooseFile(record?: typeof item): void
    read(record: typeof item, action: 'download'): Promise<void>
    retry(record: typeof item): Promise<void>
    upload(): Promise<void>
    model: vue.Ref<string>
    canDelete: vue.Ref<boolean>
    canWrite: vue.Ref<boolean>
    error: vue.Ref<string>
  }
  const exports = {} as { default: { setup(props: unknown, context: unknown): Setup } }
  new Function('require', 'exports', compiled)((name: string) => modules[name], exports)
  const scope = vue.effectScope()
  scopes.push(scope)
  const page = scope.run(() =>
    exports.default.setup(
      { kind: 'printer-profiles', instance: { callsignId: 'radio/a', blocked } },
      { expose: () => {}, emit },
    ),
  )!
  get.mockResolvedValue({ data: { items: [item], canWrite: true, canDelete } })
  await page.load()
  return { page, scope, saveFile, emit, toast }
}

it('确认前不上传，冲突不覆盖，选定原记录后才按版本更新同实例标定', async () => {
  const { page } = await open()
  expect(get).toHaveBeenCalledWith(base)
  expect(page.canDelete.value).toBe(false)
  const event = { target: { files: [file], value: '' } }
  await page.readFile(event)
  expect(page.model.value).toBe('LQ')
  page.model.value = ' '
  await page.upload()
  expect(post).not.toHaveBeenCalled()
  page.model.value = 'LQ'
  post.mockRejectedValueOnce({
    isAxiosError: true,
    response: { status: 409, data: { message: '已有标定' } },
  })
  await page.upload()
  expect(post).toHaveBeenCalledWith(base, {
    requestId: expect.stringMatching(/^[a-f0-9-]{36}$/),
    content,
    printerModel: 'LQ',
  })
  expect(page.error.value).toContain('已有标定')
  expect(put).not.toHaveBeenCalled()
  page.chooseFile(item)
  await page.readFile(event)
  put.mockResolvedValue({ data: item })
  await page.upload()
  expect(put).toHaveBeenCalledWith(base + '/config', { version: 7, content, printerModel: 'LQ' })
})

it('已删除记录仅管理者可补记，封锁时禁止写入', async () => {
  const pending = { ...item, auditPending: true, deleted: true }
  await (await open()).page.retry(pending)
  const blocked = await open(true, true)
  expect(blocked.page.canWrite.value).toBe(false)
  await blocked.page.retry(pending)
  expect(post).not.toHaveBeenCalled()
  post.mockResolvedValue({ data: { ...pending, auditPending: false } })
  await (await open(true)).page.retry(pending)
  expect(post).toHaveBeenCalledWith(base + '/config/retry-audit', { version: 7 })
})

it('拒绝访问或已切换实例时不再下载文件', async () => {
  const { page, scope, saveFile, emit } = await open()
  get.mockRejectedValueOnce({ isAxiosError: true, response: { status: 403 } })
  await page.read(item, 'download')
  expect(emit).toHaveBeenCalledWith('access-denied', expect.objectContaining({ forbidden: true }))
  get.mockResolvedValueOnce({ data: { summary: item, content } })
  const downloading = page.read(item, 'download')
  scope.stop()
  await downloading
  expect(saveFile).not.toHaveBeenCalled()
})

it('详情须与选择的实例、记录、对象版本一致且已记审计，下载文件只含正文', async () => {
  const { page, saveFile } = await open()
  for (const change of [
    { version: 8 },
    { id: 'other' },
    { callsignId: 'other' },
    { auditPending: true },
    { deleted: true },
  ]) {
    get.mockResolvedValueOnce({ data: { summary: { ...item, ...change }, content } })
    await page.read(item, 'download')
    expect(page.error.value).toContain('刷新')
    expect(saveFile).not.toHaveBeenCalled()
  }
  get.mockResolvedValueOnce({ data: { summary: item, content } })
  await page.read(item, 'download')
  expect(saveFile).toHaveBeenCalledTimes(1)
  expect(JSON.parse(await saveFile.mock.calls[0][0].text())).toEqual(content)
})

it('超时、审计失败、缺少状态或待补审计时均不提示成功', async () => {
  const { page, toast } = await open()
  await page.readFile({ target: { files: [file], value: '' } })
  post.mockRejectedValueOnce(new Error('请求超时'))
  await page.upload()
  expect(page.error.value).toContain('刷新')
  post.mockRejectedValueOnce({
    isAxiosError: true,
    response: { status: 503, data: { message: '未能记入审计' } },
  })
  await page.upload()
  expect(page.error.value).toContain('未能记入审计')
  post.mockResolvedValueOnce({ data: { ...item, auditPending: undefined } })
  await page.upload()
  expect(page.error.value).toContain('刷新')
  post.mockResolvedValueOnce({ data: { ...item, auditPending: true } })
  await page.upload()
  expect(toast.warning).toHaveBeenCalledTimes(1)
  expect(toast.success).not.toHaveBeenCalled()
  expect(
    new Set(post.mock.calls.map((call) => (call[1] as { requestId: string }).requestId)).size,
  ).toBe(1)
})
