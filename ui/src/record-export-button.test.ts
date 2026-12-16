import { readFileSync } from 'node:fs'
import { axiosInstance } from '@halo-dev/api-client'
import { AxiosError } from 'axios'
import { ModuleKind, ScriptTarget, transpileModule } from 'typescript'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import { afterEach, expect, it, vi } from 'vitest'
import * as exportsApi from './record-export-api'
import * as cardNavigation from './card-navigation'
import * as qsoQuery from './qso-query'
import * as receivedNavigation from './received-navigation'
import * as receivedForm from './received-form'
import * as eyeballPresentation from './eyeball-presentation'
import * as tableOrder from './table-order'

vi.mock('@halo-dev/api-client', () => ({ axiosInstance: { get: vi.fn() } }))
const get = vi.mocked(axiosInstance.get)
const saveFile = vi.fn()
interface Node {
  tag: string
  text: string
  props: Record<string, unknown>
  children: Node[]
  parent: Node | null
}
const node = (tag: string, text = ''): Node => ({
  tag,
  text,
  props: {},
  children: [],
  parent: null,
})
const renderer = vue.createRenderer<Node, Node>({
  patchProp: (node, key, _, value) => (node.props[key] = value),
  insert(child, parent, anchor) {
    if (child.parent) child.parent.children = child.parent.children.filter((node) => node !== child)
    child.parent = parent
    parent.children.splice(
      anchor ? parent.children.indexOf(anchor) : parent.children.length,
      0,
      child,
    )
  },
  remove(child) {
    if (child.parent) child.parent.children = child.parent.children.filter((node) => node !== child)
    child.parent = null
  },
  createElement: (tag) => node(tag),
  createText: (text) => node('#text', text),
  createComment: (text) => node('#comment', text),
  setText: (node, text) => (node.text = text),
  setElementText(node, text) {
    node.text = text
    node.children = []
  },
  parentNode: (node) => node.parent,
  nextSibling: (node) => node.parent?.children[node.parent.children.indexOf(node) + 1] ?? null,
})
const all = (node: Node): Node[] => [node, ...node.children.flatMap(all)]
const text = (node: Node): string =>
  (node.tag === '#comment' ? '' : node.text) + node.children.map(text).join(' ')
const source = readFileSync(new URL('./components/RecordExportButton.vue', import.meta.url), 'utf8')
const script = compileScript(parse(source, { filename: 'RecordExportButton.vue' }).descriptor, {
  id: 'record-export',
  inlineTemplate: true,
})
const compiled = transpileModule(script.content, {
  compilerOptions: { module: ModuleKind.CommonJS, target: ScriptTarget.ES2022 },
}).outputText
const module = {} as { default: vue.Component }
new Function('require', 'exports', compiled)((name: string) => {
  if (name === 'vue') return vue
  if (name === '../record-export-api') return exportsApi
  if (name === '../save-download') return { saveFile }
  if (name === '@halo-dev/components')
    return {
      VButton: vue.defineComponent({
        props: ['disabled', 'loading'],
        setup:
          (props, { attrs, slots }) =>
          () =>
            vue.h('button', { ...attrs, ...props }, slots.default?.()),
      }),
    }
  throw new Error(`Unexpected dependency ${name}`)
}, module)
const apps: vue.App[] = []
afterEach(() => {
  apps.splice(0).forEach((app) => app.unmount())
  get.mockReset()
  saveFile.mockReset()
})
const settle = async () => {
  for (let i = 0; i < 6; i++) {
    await Promise.resolve()
    await vue.nextTick()
  }
}
const csv = () => ({ data: new Blob(['卡号\r\nC001\r\n'], { type: 'text/csv' }), headers: {} })
function mount() {
  const props = vue.reactive({
    callsignId: 'station/a',
    kind: 'cards' as exportsApi.RecordExportKind,
    query: { keyword: 'APPLIED', deliveryForm: 'PAPER' } as exportsApi.RecordExportQuery,
    total: 35,
    disabled: false,
  })
  const denied = vi.fn()
  const root = node('root')
  const app = renderer.createApp({
    render: () => vue.h(module.default, { ...props, onAccessDenied: denied }),
  })
  app.mount(root)
  apps.push(app)
  const button = () => all(root).find((node) => node.tag === 'button')!
  const click = () => (button().props.onClick as () => Promise<void>)()
  return { props, root, app, denied, button, click }
}
function pending() {
  let resolve!: (value: ReturnType<typeof csv>) => void
  let reject!: (error: unknown) => void
  const promise = new Promise<ReturnType<typeof csv>>((yes, no) => {
    resolve = yes
    reject = no
  })
  return { promise, resolve, reject }
}

it('下载全部匹配条件的文件，忙碌时不重复提交，成功后提示浏览器下载', async () => {
  const request = pending()
  get.mockReturnValue(request.promise)
  const view = mount()
  const first = view.click()
  await vue.nextTick()
  expect(view.button().props.disabled).toBe(true)
  await view.click()
  expect(get).toHaveBeenCalledExactlyOnceWith(
    '/apis/console.api.qsl.halo.run/v1alpha1/instances/station%2Fa/record-exports/cards',
    { params: { keyword: 'APPLIED', deliveryForm: 'PAPER' }, responseType: 'blob' },
  )
  const result = csv()
  request.resolve(result)
  await first
  await settle()
  expect(saveFile).toHaveBeenCalledExactlyOnceWith(result.data, 'cards.csv')
  expect(text(view.root)).toContain('已发起 CSV 下载')
})

it.each(['instance', 'filter', 'permission', 'unmount'])(
  '%s 改变后，迟到文件不下载',
  async (change) => {
    const request = pending()
    get.mockReturnValue(request.promise)
    const view = mount()
    const running = view.click()
    if (change === 'instance') view.props.callsignId = 'station/b'
    if (change === 'filter') view.props.query.keyword = 'NEW'
    if (change === 'permission') view.props.disabled = true
    if (change === 'unmount') view.app.unmount()
    await vue.nextTick()
    request.resolve(csv())
    await running
    expect(saveFile).not.toHaveBeenCalled()
  },
)

it('服务错误显示原因且允许重试；筛选切换清除旧错误', async () => {
  get
    .mockRejectedValueOnce(
      new AxiosError('failure', 'ERR_BAD_RESPONSE', undefined, null, {
        status: 503,
        headers: {},
        data: new Blob(['{"message":"资料待核对，未生成 CSV"}'], { type: 'application/json' }),
      } as never),
    )
    .mockResolvedValueOnce(csv())
  const view = mount()
  await view.click()
  await settle()
  expect(text(view.root)).toContain('资料待核对，未生成 CSV')
  expect(saveFile).not.toHaveBeenCalled()
  await view.click()
  await settle()
  expect(saveFile).toHaveBeenCalledTimes(1)
  expect(text(view.root)).not.toContain('资料待核对')
  view.props.query.keyword = 'CHANGED'
  await vue.nextTick()
  expect(text(view.root)).not.toContain('已发起 CSV 下载')
})

it('权限失败通知页面；旧实例的迟到权限失败不干扰新实例', async () => {
  const deniedError = new AxiosError('denied', 'ERR_BAD_RESPONSE', undefined, null, {
    status: 403,
    headers: {},
    data: new Blob(['{}'], { type: 'application/json' }),
  } as never)
  const request = pending()
  get.mockReturnValueOnce(request.promise).mockRejectedValueOnce(deniedError)
  const view = mount()
  const old = view.click()
  view.props.callsignId = 'station/b'
  await vue.nextTick()
  request.reject(deniedError)
  await old
  expect(view.denied).not.toHaveBeenCalled()
  await view.click()
  await settle()
  expect(view.denied).toHaveBeenCalledWith(
    expect.objectContaining({ forbidden: true, status: 403 }),
  )
  expect(saveFile).not.toHaveBeenCalled()
})

it('无数据或无权限时禁用；超过上限明确提示而不截取导出', async () => {
  const view = mount()
  for (const values of [
    { total: 0, disabled: false },
    { total: 5, disabled: true },
  ]) {
    Object.assign(view.props, values)
    await vue.nextTick()
    expect(view.button().props.disabled).toBe(true)
    await view.click()
  }
  Object.assign(view.props, { total: 5001, disabled: false })
  await vue.nextTick()
  await view.click()
  await settle()
  expect(text(view.root)).toContain('最多导出 5000 条')
  expect(text(view.root)).toContain('不会截取部分记录')
  expect(get).not.toHaveBeenCalled()
  expect(saveFile).not.toHaveBeenCalled()
})

// Render each actual list to verify its applied scope reaches the shared download control.
function mountList(filename: string, query: Record<string, string>, extraProps: object = {}) {
  const route = vue.reactive({ query, fullPath: '/records' })
  const instance = vue.reactive({
    callsignId: 'station/a',
    callsign: 'BI1AAA',
    blocked: false,
    permissions: {
      p02Operate: false,
      p02Manage: true,
      p03Operate: false,
      p03Manage: true,
      readAudit: false,
      viewDeletedCards: true,
      canContinueCards: true,
    },
  })
  const wrapper = vue.defineComponent({
    setup:
      (_, { slots }) =>
      () =>
        vue.h('section', [slots.header?.(), slots.default?.(), slots.footer?.()]),
  })
  const empty = vue.defineComponent(() => () => null)
  const exportControl = vue.defineComponent({
    props: ['callsignId', 'kind', 'query', 'total', 'disabled'],
    setup: (props) => () => vue.h('export-control', { ...props }),
  })
  const field = vue.defineComponent({
    props: ['modelValue'],
    emits: ['update:modelValue'],
    setup:
      (props, { emit }) =>
      () =>
        vue.h('input', {
          'data-search': true,
          value: props.modelValue,
          onInput: (value: string) => emit('update:modelValue', value),
        }),
  })
  let requests = 0
  const dependencies: Record<string, unknown> = {
    vue,
    '@halo-dev/components': { VCard: wrapper, VButton: wrapper, VAlert: empty, VEmpty: empty },
    '@halo-dev/ui-shared': {
      stores: { currentUser: () => ({ currentUser: { user: { metadata: { name: 'reader' } } } }) },
    },
    'vue-router': {
      useRoute: () => route,
      useRouter: () => ({ push: vi.fn() }),
      RouterLink: empty,
    },
    '../table-order': tableOrder,
    '../card-navigation': cardNavigation,
    '../qso-query': qsoQuery,
    '../received-navigation': receivedNavigation,
    '../received-form': receivedForm,
    '../eyeball-presentation': eyeballPresentation,
    '../use-time-display': { useTimeDisplay: () => ({ timeZone: vue.ref('UTC') }) },
    '../use-scoped-request': {
      useScopedRequest: () => ({
        data: vue.ref(requests++ === 0 ? { items: [], page: 3, size: 20, total: 45 } : undefined),
        loading: vue.ref(false),
        failure: vue.ref(undefined),
        run: vi.fn(),
        clear: vi.fn(),
      }),
    },
    '../api': {},
    '../time-display': {},
    '../card-records-api': {},
    '../card-api': {},
    '../qso-query-api': {},
    '../received-api': {},
    '../eyeball-api': {},
    '../preissued-card-api': {},
    '../card-build-api': { canOpenCardBuild: () => false },
    '../use-unsaved-form': { useUnsavedForm: () => undefined },
    '../preissued-batch-recovery': { readPreissuedBatch: () => undefined },
    '../save-download': { saveFile },
    '../components/RecordExportButton.vue': { default: exportControl },
    '../components/HeaderSearchField.vue': { default: field },
    '../components/ListCardHeader.vue': { default: wrapper },
  }
  const source = readFileSync(new URL(`./views/${filename}.vue`, import.meta.url), 'utf8')
  const script = compileScript(parse(source, { filename }).descriptor, {
    id: filename,
    inlineTemplate: true,
  })
  const code = transpileModule(script.content, {
    compilerOptions: { module: ModuleKind.CommonJS },
  }).outputText
  const compiled = {} as { default: vue.Component }
  new Function('require', 'exports', code)((name: string) => {
    if (name in dependencies) return dependencies[name]
    if (name.endsWith('.vue')) return { default: empty }
    throw new Error(`Unexpected list dependency ${name}`)
  }, compiled)
  const root = node('root')
  const app = renderer.createApp({
    render: () => vue.h(compiled.default, { instance, ...extraProps }),
  })
  app.component('FormKit', empty)
  apps.push(app)
  app.mount(root)
  return {
    root,
    route,
    instance,
    control: () => all(root).find((node) => node.tag === 'export-control'),
  }
}

it.each([
  [
    'CardRecords',
    {
      keyword: 'APPLIED',
      type: 'QSL',
      cardDesignId: 'design',
      stage: 'MADE',
      released: 'false',
      delivery: 'DISPATCHED',
      deleted: 'true',
      idOrder: 'ASC',
      page: '3',
    },
    { deliveryForm: 'PAPER' },
    'cards',
    {
      keyword: 'APPLIED',
      type: 'QSL',
      cardDesignId: 'design',
      stage: 'MADE',
      released: false,
      delivery: 'DISPATCHED',
      deleted: true,
      pending: false,
      idOrder: 'ASC',
      deliveryForm: 'PAPER',
    },
  ],
  [
    'CardRecords',
    { keyword: 'APPLIED', type: 'QSL', pending: 'true', page: '3' },
    { deliveryForm: 'PAPER', eyeballOnly: true },
    'cards',
    { keyword: 'APPLIED', eyeballOnly: true, pending: true, deleted: false, deliveryForm: 'PAPER' },
  ],
  [
    'CardRecords',
    {
      keyword: 'APPLIED',
      type: 'QSL',
      stage: 'MADE',
      delivery: 'VOIDED',
      deleted: 'true',
      page: '3',
    },
    { deliveryForm: 'ELECTRONIC' },
    'cards',
    {
      keyword: 'APPLIED',
      delivery: 'VOIDED',
      pending: false,
      deleted: false,
      deliveryForm: 'ELECTRONIC',
    },
  ],
  [
    'ReceivedItems',
    {
      keyword: 'APPLIED',
      kind: 'EYEBALL',
      number: 'R-2',
      call: 'BG1BBB/P',
      from: '2026-01-01',
      to: '2026-12-31',
      deleted: 'true',
      sortBy: 'DATE',
      order: 'ASC',
      page: '3',
    },
    {},
    'received-items',
    {
      keyword: 'APPLIED',
      kind: 'EYEBALL',
      number: 'R-2',
      call: 'BG1BBB/P',
      from: '2026-01-01',
      to: '2026-12-31',
      deleted: true,
      sortBy: 'DATE',
      order: 'ASC',
    },
  ],
  [
    'QsoRecords',
    {
      qsoKeyword: 'APPLIED',
      qsoCall: 'BG1BBB/P',
      qsoFrom: '2026-01-01',
      qsoTo: '2026-12-31',
      qsoActivityId: 'activity',
      qsoBand: '20M',
      qsoMode: 'CW',
      qsoTag: 'test',
      qsoDeleted: 'true',
      sortBy: 'CALL',
      order: 'ASC',
      page: '3',
    },
    {},
    'qsos',
    {
      keyword: 'APPLIED',
      call: 'BG1BBB/P',
      from: '2026-01-01',
      to: '2026-12-31',
      activityId: 'activity',
      band: '20M',
      mode: 'CW',
      tag: 'test',
      deleted: true,
      sortBy: 'CALL',
      order: 'ASC',
    },
  ],
  [
    'EyeballExchanges',
    { kind: 'OFFLINE', idOrder: 'ASC', page: '3' },
    {},
    'eyeball-exchanges',
    { kind: 'OFFLINE', idOrder: 'ASC' },
  ],
  ['PreissuedCards', { page: '3' }, {}, 'preissued-cards', {}],
] as const)(
  '%s 实际页面只传已应用筛选，导出数量使用跨页总数',
  async (filename, query, props, kind, expected) => {
    const view = mountList(filename, { ...query }, props)
    await settle()
    const control = view.control()!
    expect(control.props).toMatchObject({
      callsignId: 'station/a',
      kind,
      total: 45,
      disabled: false,
    })
    expect(JSON.parse(JSON.stringify(control.props.query))).toEqual(expected)
    const search = all(view.root).find((node) => node.props['data-search'])
    if (search) {
      ;(search.props.onInput as (value: string) => void)('UNAPPLIED')
      await vue.nextTick()
      expect(JSON.parse(JSON.stringify(view.control()!.props.query))).toEqual(expected)
    }
  },
)

it('列表导出沿用通联、已删除卡片/实物与预制发卡权限', async () => {
  const qso = mountList('QsoRecords', { qsoDeleted: 'true' })
  qso.instance.permissions.p02Manage = false
  const card = mountList('CardRecords', { deleted: 'true' }, { deliveryForm: 'PAPER' })
  card.instance.permissions.viewDeletedCards = false
  const received = mountList('ReceivedItems', { deleted: 'true' })
  received.instance.permissions.p03Manage = false
  const preissued = mountList('PreissuedCards', {})
  preissued.instance.permissions.canContinueCards = false
  await settle()
  expect(qso.control()).toBeUndefined()
  expect(card.control()?.props.disabled).toBe(true)
  expect(received.control()?.props.disabled).toBe(true)
  expect(preissued.control()?.props.disabled).toBe(true)
})
