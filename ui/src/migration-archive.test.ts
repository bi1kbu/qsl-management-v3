import { readFileSync } from 'node:fs'
import * as vue from 'vue'
import { compileScript, compileTemplate, parse } from 'vue/compiler-sfc'
import { ModuleKind, transpileModule } from 'typescript'
import { afterEach, expect, it, vi } from 'vitest'
import type { MigrationArchivePage, MigrationArchivedSource } from './migration-api'
import * as failure from './request-failure'

const filename = 'MigrationSourceArchive.vue'
const source = readFileSync(new URL(`./components/${filename}`, import.meta.url), 'utf8')
const script = compileScript(parse(source, { filename }).descriptor, { id: filename })
const compiled = transpileModule(script.content, {
  compilerOptions: { module: ModuleKind.CommonJS },
}).outputText

interface ArchiveSetup {
  archive: vue.Ref<MigrationArchivePage | undefined>
  source: vue.Ref<MigrationArchivedSource | undefined>
  sourceError: vue.Ref<string>
  error: vue.Ref<string>
  denied: vue.Ref<boolean>
  loadArchive(page?: number, kind?: string): Promise<void>
  openSource(ordinal: number): Promise<void>
  closeSource(): void
}

const scopes: vue.EffectScope[] = []
afterEach(() => scopes.splice(0).forEach((scope) => scope.stop()))

it('原资料核对模板可由生产 Vue 模板编译器解析', () => {
  const template = parse(source, { filename }).descriptor.template
  if (!template) throw new Error('Expected archive template')
  const result = compileTemplate({
    source: template.content,
    filename,
    id: filename,
    compilerOptions: { bindingMetadata: script.bindings },
  })
  expect(result.errors).toEqual([])
})

async function openArchive() {
  const props = vue.reactive({ jobId: 'job-1' })
  const api = {
    archive: vi
      .fn<(id: string, page: number, kind: string) => Promise<MigrationArchivePage>>()
      .mockImplementation(async (_id, page) => ({
        page,
        total: 25,
        kinds: ['SystemSetting', 'CardRecord'],
        items: [{ ordinal: 0, kind: 'SystemSetting', name: 'source-0' }],
      })),
    archivedSource: vi
      .fn<(id: string, ordinal: number) => Promise<MigrationArchivedSource>>()
      .mockImplementation(async (_id, ordinal) => ({
        ordinal,
        kind: 'SystemSetting',
        name: `source-${ordinal}`,
        originalJson: '{}',
      })),
  }
  const beforeUnmount: (() => void)[] = []
  const emit = vi.fn()
  const modules: Record<string, unknown> = {
    vue: { ...vue, onBeforeUnmount: (callback: () => void) => beforeUnmount.push(callback) },
    '@halo-dev/components': {},
    '../migration-api': { migrationApi: api },
    '../request-failure': failure,
  }
  const exports = {} as { default: { setup: (props: unknown, context: unknown) => ArchiveSetup } }
  new Function('require', 'exports', compiled)((name: string) => {
    if (name.endsWith('.vue')) return { default: {} }
    if (!(name in modules)) throw new Error(`Unexpected dependency: ${name}`)
    return modules[name]
  }, exports)
  const scope = vue.effectScope()
  scopes.push(scope)
  const page = scope.run(() => exports.default.setup(props, { expose: () => {}, emit }))!
  await vue.nextTick()
  return { page, api, props, emit, unmount: () => beforeUnmount.forEach((run) => run()) }
}

it('完成任务目录只加载摘要，逐条主动打开原文且可立即关闭', async () => {
  const { page, api } = await openArchive()
  expect(api.archive).toHaveBeenCalledWith('job-1', 1, '', 'ASC')
  expect(api.archivedSource).not.toHaveBeenCalled()
  expect(page.source.value).toBeUndefined()
  await page.openSource(0)
  expect(api.archivedSource).toHaveBeenCalledWith('job-1', 0)
  expect(page.source.value?.ordinal).toBe(0)
  page.closeSource()
  expect(page.source.value).toBeUndefined()
})

it('筛选和翻页均清除当前原文，翻页复用已应用类型', async () => {
  const { page, api } = await openArchive()
  await page.openSource(0)
  await page.loadArchive(1, 'CardRecord')
  expect(page.source.value).toBeUndefined()
  await page.openSource(1)
  await page.loadArchive(2)
  expect(api.archive).toHaveBeenLastCalledWith('job-1', 2, 'CardRecord', 'ASC')
  expect(page.archive.value?.page).toBe(2)
  expect(page.source.value).toBeUndefined()
})

it('切换任务清原文并丢弃上一任务迟到的原文响应', async () => {
  const { page, api, props } = await openArchive()
  let finish: ((value: MigrationArchivedSource) => void) | undefined
  api.archivedSource.mockImplementationOnce(
    () =>
      new Promise((resolve) => {
        finish = resolve
      }),
  )
  const pending = page.openSource(0)
  props.jobId = 'job-2'
  await vue.nextTick()
  if (!finish) throw new Error('Expected pending source read')
  finish({ ordinal: 0, kind: 'SystemSetting', name: 'source-0', originalJson: '{}' })
  await pending
  expect(page.source.value).toBeUndefined()
  expect(api.archive).toHaveBeenLastCalledWith('job-2', 1, '', 'ASC')
})

it('关闭原文后迟到响应不重新显示，离页清除已读取原文', async () => {
  const { page, api, unmount } = await openArchive()
  let finish: ((value: MigrationArchivedSource) => void) | undefined
  api.archivedSource.mockImplementationOnce(
    () =>
      new Promise((resolve) => {
        finish = resolve
      }),
  )
  const pending = page.openSource(0)
  page.closeSource()
  if (!finish) throw new Error('Expected pending source read')
  finish({ ordinal: 0, kind: 'SystemSetting', name: 'source-0', originalJson: '{}' })
  await pending
  expect(page.source.value).toBeUndefined()
  await page.openSource(1)
  expect(page.source.value?.ordinal).toBe(1)
  unmount()
  expect(page.source.value).toBeUndefined()
  expect(page.archive.value).toBeUndefined()
})

it.each([401, 403])('原文请求HTTP %i即清私有内容并通知父页撤权', async (status) => {
  const { page, api, emit } = await openArchive()
  await page.openSource(0)
  const cause = { isAxiosError: true, response: { status, data: {} } }
  api.archivedSource.mockRejectedValueOnce(cause)
  await page.openSource(1)
  expect(page.source.value).toBeUndefined()
  expect(page.archive.value).toBeUndefined()
  expect(page.denied.value).toBe(true)
  expect(emit).toHaveBeenCalledWith('forbidden', cause)
})

it('目录与原文失败分别显示错误，不将读取失败当作空目录或旧原文', async () => {
  const { page, api } = await openArchive()
  await page.openSource(0)
  api.archivedSource.mockRejectedValueOnce(new Error('source read failed'))
  await page.openSource(1)
  expect(page.source.value).toBeUndefined()
  expect(page.sourceError.value).toBe('source read failed')
  api.archive.mockRejectedValueOnce(new Error('list failed'))
  await page.loadArchive(2)
  expect(page.archive.value).toBeUndefined()
  expect(page.error.value).toBe('list failed')
})
