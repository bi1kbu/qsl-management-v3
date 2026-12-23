import { readFileSync } from 'node:fs'
import { axiosInstance } from '@halo-dev/api-client'
import { ModuleKind, ScriptTarget, transpileModule } from 'typescript'
import { afterEach, expect, it, vi } from 'vitest'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import { printBindingApi, type PrintBinding, type PrintDesign } from './print-binding-api'
import * as bindings from './print-bindings'
import type { PrintFileSummary } from './print-file-api'
import { writeFailure } from './request-failure'
import { createSubmission } from './submission'

vi.mock('@halo-dev/api-client', () => ({
  axiosInstance: { get: vi.fn(), post: vi.fn(), put: vi.fn() },
}))
const get = vi.mocked(axiosInstance.get)
const post = vi.mocked(axiosInstance.post)
const put = vi.mocked(axiosInstance.put)
const scope = '/apis/console.api.qsl.halo.run/v1alpha1/print-instances/radio%2Fa'
const base = scope + '/template-bindings'
const design: PrintDesign = {
  cardDesignId: 'design-1',
  name: '纪念卡',
  designVersion: 'v5',
  designLayoutKey: 'dl1-new',
  qsoCapacity: 2,
  enabled: true,
  auditPending: false,
  printSide: 'BACK',
  printImage: null,
  usages: { qsl: true, eyeballOnline: true, eyeballOffline: true },
}
const common = {
  callsignId: 'radio/a',
  updatedAt: '2026-12-23T00:00:00Z',
  updatedBy: 'operator',
  auditPending: false,
  deleted: false,
}
const template: PrintFileSummary = {
  ...common,
  id: 'template1',
  version: 9,
  name: '纪念卡模板',
  formatVersion: 1,
  printerModel: null,
  widthMm: 140,
  heightMm: 90,
  orientation: null,
  paperSource: null,
  feedMode: null,
  templateRevision: 'tr1-new',
  bindingHints: { supportedTypes: ['QSL'], qsoCapacity: 2 },
}
const other = { ...template, id: 'template2', version: 10 }
const binding: PrintBinding = {
  ...common,
  id: 'binding/a',
  cardDesignId: design.cardDesignId,
  cardType: 'QSL',
  designLayoutKey: 'dl1-old',
  templateId: template.id,
  templateVersion: 9,
  templateRevision: 'tr1-old',
  version: 5,
  state: 'DESIGN_CHANGED',
}

it('按 ID 合并全部分页卡款和现有关联，同名卡款用途互不干扰，保留失效和解除待补项', async () => {
  const items = [
    binding,
    { ...binding, id: 'b', cardDesignId: 'missing', state: 'DESIGN_UNAVAILABLE' },
    {
      ...binding,
      id: 'c',
      cardType: 'EYEBALL_ONLINE',
      templateId: 'missing',
      state: 'TEMPLATE_UNAVAILABLE',
    },
    {
      ...binding,
      id: 'd',
      cardType: 'EYEBALL_OFFLINE',
      auditPending: true,
      deleted: true,
      state: 'AUDIT_PENDING',
    },
  ]
  const page = (n: number, id: string) => ({
    data: { page: n, size: 1, total: 2, items: [{ ...design, cardDesignId: id }] },
  })
  get
    .mockResolvedValueOnce({ data: { items, canManage: true } })
    .mockResolvedValueOnce(page(1, design.cardDesignId))
    .mockResolvedValueOnce(page(2, 'design-2'))
  const catalog = await printBindingApi('radio/a').catalog()
  expect(get).toHaveBeenCalledWith(base)
  expect(get).toHaveBeenLastCalledWith(scope + '/designs', { params: { page: 2, size: 100 } })
  const rows = bindings.bindingRows(catalog, [other, template])
  expect(rows).toHaveLength(7)
  expect(rows[0].template?.id).toBe(template.id)
  expect(rows[1].design).toBeUndefined()
  expect(rows[2].template).toBeUndefined()
  expect(rows.slice(4).map((row) => row.cardType)).toEqual([
    'QSL',
    'EYEBALL_ONLINE',
    'EYEBALL_OFFLINE',
  ])
  expect(bindings.referenceCounts(catalog.items).get(template.id)).toBe(2)
})

it('QSL 模板容量必须严格相等，眼球只按用途匹配，排除删除、手选和审计待补', () => {
  const [qsl, online, offline] = bindings.bindingRows(
    { items: [], designs: [design], canManage: true },
    [],
  )
  const eye: PrintFileSummary = {
    ...template,
    bindingHints: { supportedTypes: ['EYEBALL_ONLINE', 'EYEBALL_OFFLINE'], qsoCapacity: null },
  }
  expect(bindings.matchesTemplate(qsl, template)).toBe(true)
  for (const qsoCapacity of [1, 3, null]) {
    expect(
      bindings.matchesTemplate(qsl, {
        ...template,
        bindingHints: { supportedTypes: ['QSL'], qsoCapacity },
      }),
    ).toBe(false)
  }
  expect(bindings.matchesTemplate(online, template)).toBe(false)
  expect(bindings.matchesTemplate(online, eye)).toBe(true)
  expect(bindings.matchesTemplate(offline, eye)).toBe(true)
  for (const changes of [{ deleted: true }, { auditPending: true }, { bindingHints: null }]) {
    expect(bindings.matchesTemplate(qsl, { ...template, ...changes })).toBe(false)
  }
  expect(bindings.canChooseTemplate({ ...qsl, design: { ...design, auditPending: true } })).toBe(
    false,
  )
  expect(
    bindings.canChooseTemplate({ ...qsl, binding: { ...binding, state: 'AUDIT_PENDING' } }),
  ).toBe(false)
})

const filename = 'PrintTemplateBindings.vue'
const source = readFileSync(new URL(`./components/${filename}`, import.meta.url), 'utf8')
const script = compileScript(parse(source, { filename }).descriptor, { id: filename })
const compiled = transpileModule(script.content, {
  compilerOptions: { module: ModuleKind.CommonJS, target: ScriptTarget.ES2022 },
}).outputText
const scopes: vue.EffectScope[] = []
afterEach(() => {
  scopes.splice(0).forEach((scope) => scope.stop())
  vi.resetAllMocks()
})
function openPage(items: PrintBinding[], canManage = true, blocked = false) {
  const emit = vi.fn()
  const toast = { success: vi.fn(), warning: vi.fn() }
  const modules: Record<string, unknown> = {
    vue,
    'vue-router': { useRoute: () => ({ query: { cardDesignId: design.cardDesignId } }) },
    '@halo-dev/components': {
      Dialog: { warning: (options: { onConfirm(): void }) => options.onConfirm() },
      Toast: toast,
    },
    '../print-binding-api': { printBindingApi },
    '../print-bindings': bindings,
    '../card-presentation': { cardTypeText: (value: string) => value },
    '../request-failure': { writeFailure },
    '../submission': { createSubmission },
    '../use-unsaved-form': { useUnsavedForm: () => {} },
    '../print-files': {},
    './ImagePreview.vue': {},
    './ListCardHeader.vue': {},
    './ListFilterToggle.vue': {},
    './ListPagination.vue': {},
    './RequestState.vue': {},
  }
  type Setup = {
    rows: vue.Ref<bindings.BindingRow[]>
    templateId: vue.Ref<string>
    error: vue.Ref<string>
    open(row: bindings.BindingRow): void
    save(): Promise<void>
    remove(row: bindings.BindingRow): void
    retry(row: bindings.BindingRow): Promise<void>
  }
  const exports = {} as { default: { setup(props: unknown, context: unknown): Setup } }
  new Function('require', 'exports', compiled)((name: string) => modules[name], exports)
  const scope = vue.effectScope()
  scopes.push(scope)
  const page = scope.run(() =>
    exports.default.setup(
      {
        instance: { callsignId: 'radio/a', blocked },
        catalog: { canManage, items, designs: [design, { ...design, cardDesignId: 'other' }] },
        templates: [template, other],
        locked: false,
      },
      { emit, expose: () => {} },
    ),
  )!
  return { page, emit, toast }
}

it('选择模板须显式确认，使用共享记录 ID、当前版式与对象版本，确认新版和更换不改用途', async () => {
  const { page, emit, toast } = openPage([])
  expect(page.rows.value).toHaveLength(3)
  page.open(page.rows.value[0])
  await page.save()
  expect(post).not.toHaveBeenCalled()
  page.templateId.value = other.id
  const target = {
    templateId: other.id,
    templateVersion: other.version,
    designLayoutKey: design.designLayoutKey,
  }
  post.mockResolvedValueOnce({ data: { ...binding, ...target, state: 'READY' } })
  await page.save()
  expect(post).toHaveBeenCalledWith(base, {
    ...target,
    requestId: expect.stringMatching(/^[a-f0-9-]{36}$/),
    cardDesignId: design.cardDesignId,
    cardType: 'QSL',
  })
  expect(emit).toHaveBeenCalledWith('refresh')
  expect(toast.success).toHaveBeenCalledOnce()
  for (const choice of [template, other]) {
    const { page } = openPage([binding])
    page.open(page.rows.value[0])
    page.templateId.value = choice.id
    put.mockResolvedValueOnce({
      data: { ...binding, ...target, templateId: choice.id, state: 'READY' },
    })
    await page.save()
    expect(put).toHaveBeenLastCalledWith(base + '/binding%2Fa', {
      version: binding.version,
      templateId: choice.id,
      templateVersion: choice.version,
      designLayoutKey: design.designLayoutKey,
    })
  }
})

it('无管理权限或封锁时不能写，关联本身待补才发补记，解除按原版本提交', async () => {
  const pending: PrintBinding = {
    ...binding,
    deleted: true,
    auditPending: true,
    state: 'AUDIT_PENDING',
  }
  for (const { page } of [openPage([binding], false), openPage([binding], true, true)]) {
    page.open(page.rows.value[0])
    await page.save()
    page.remove(page.rows.value[0])
  }
  expect(put).not.toHaveBeenCalled()
  expect(post).not.toHaveBeenCalled()
  const targetPending = openPage([{ ...binding, state: 'AUDIT_PENDING' }]).page
  await targetPending.retry(targetPending.rows.value[0])
  expect(post).not.toHaveBeenCalled()
  const { page } = openPage([binding])
  post.mockResolvedValue({ data: { ...binding, deleted: true, state: 'DELETED' } })
  page.remove(page.rows.value[0])
  expect(post).toHaveBeenCalledWith(base + '/binding%2Fa/delete', { version: binding.version })
  const retry = openPage([pending]).page
  await retry.retry(retry.rows.value[0])
  expect(post).toHaveBeenLastCalledWith(base + '/binding%2Fa/retry-audit', {
    version: binding.version,
  })
})

it.each([409, 503])('写入返回 %i 后刷新前不自动覆盖或再次提交', async (status) => {
  const { page, toast } = openPage([binding])
  page.open(page.rows.value[0])
  put.mockRejectedValueOnce({
    isAxiosError: true,
    response: { status, data: { message: '请核对' } },
  })
  await page.save()
  await page.save()
  expect(put).toHaveBeenCalledOnce()
  expect(page.error.value).toContain('请核对')
  expect(toast.success).not.toHaveBeenCalled()
})

it.each(['DELETED', 'AUDIT_PENDING'])(
  '新增请求重放返回 %s 时只提示核对，不报关联成功',
  async (state) => {
    const { page, toast } = openPage([])
    page.open(page.rows.value[0])
    page.templateId.value = template.id
    post.mockResolvedValueOnce({
      data: {
        ...binding,
        state,
        deleted: state === 'DELETED',
        auditPending: state === 'AUDIT_PENDING',
      },
    })
    await page.save()
    expect(toast.warning).toHaveBeenCalledOnce()
    expect(toast.success).not.toHaveBeenCalled()
  },
)
