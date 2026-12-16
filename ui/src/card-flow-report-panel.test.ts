import { readFileSync } from 'node:fs'
import { axiosInstance } from '@halo-dev/api-client'
import { ModuleKind, ScriptTarget, transpileModule } from 'typescript'
import { afterEach, expect, it, vi } from 'vitest'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import { readCardFlowReport, type CardFlowReport } from './card-flow-api'
import { useScopedRequest } from './use-scoped-request'

vi.mock('@halo-dev/api-client', () => ({ axiosInstance: { get: vi.fn() } }))

interface Node {
  tag: string
  text: string
  props: Record<string, unknown>
  children: Node[]
  parent: Node | null
}
const element = (tag: string, text = ''): Node => ({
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
  createElement: (tag) => element(tag),
  createText: (text) => element('#text', text),
  createComment: (text) => element('#comment', text),
  setText: (node, text) => (node.text = text),
  setElementText(node, text) {
    node.text = text
    node.children = []
  },
  parentNode: (node) => node.parent,
  nextSibling: (node) => node.parent?.children[node.parent.children.indexOf(node) + 1] ?? null,
})
const descendants = (node: Node): Node[] => [node, ...node.children.flatMap(descendants)]
const visibleText = (node: Node): string =>
  (node.tag === '#comment' ? '' : node.text) + node.children.map(visibleText).join(' ')
const ui = {
  VCard: vue.defineComponent({
    props: ['title'],
    setup:
      (props, { slots }) =>
      () =>
        vue.h('section', [vue.h('h2', props.title), slots.default?.()]),
  }),
  VButton: vue.defineComponent({
    props: ['disabled'],
    setup:
      (props, { attrs, slots }) =>
      () =>
        vue.h('button', { ...attrs, disabled: props.disabled }, slots.default?.()),
  }),
  VAlert: vue.defineComponent({
    props: ['title', 'description', 'type', 'closable'],
    setup:
      (props, { slots, attrs }) =>
      () =>
        vue.h('aside', attrs, [props.title, props.description, slots.actions?.()]),
  }),
}

function component(filename: string, dependencies: Record<string, unknown>) {
  const source = readFileSync(new URL(`./components/${filename}`, import.meta.url), 'utf8')
  const script = compileScript(parse(source, { filename }).descriptor, {
    id: filename,
    inlineTemplate: true,
  })
  const compiled = transpileModule(script.content, {
    compilerOptions: { module: ModuleKind.CommonJS, target: ScriptTarget.ES2022 },
  }).outputText
  const exports = {} as { default: vue.Component }
  new Function('require', 'exports', compiled)((name: string) => {
    if (name === 'vue') return vue
    if (name === '@halo-dev/components') return ui
    if (name in dependencies) return dependencies[name]
    throw new Error(`Unexpected panel dependency ${name}`)
  }, exports)
  return exports.default
}
const requestState = component('RequestState.vue', {
  './LoadingHint.vue': { default: () => vue.h('p', '正在读取') },
})
const panel = component('CardFlowReportPanel.vue', {
  '../card-flow-api': { readCardFlowReport },
  '../use-scoped-request': { useScopedRequest },
  './RequestState.vue': { default: requestState },
  './CardFlowChart.vue': {
    default: vue.defineComponent({
      props: ['months'],
      setup: (props) => () => vue.h('chart', { months: props.months }),
    }),
  },
})
const apps: vue.App[] = []
afterEach(() => {
  apps.splice(0).forEach((app) => app.unmount())
  vi.mocked(axiosInstance.get).mockReset()
})
function mount(manages = true) {
  const props = vue.reactive({
    instance: { callsignId: 'station/a', permissions: { canManageExistingCards: manages } },
  })
  const root = element('root')
  const app = renderer.createApp({ render: () => vue.h(panel, props) })
  app.component(
    'FormKit',
    vue.defineComponent({
      props: ['modelValue', 'type', 'label', 'delay'],
      emits: ['update:modelValue'],
      setup:
        (props, { emit }) =>
        () =>
          vue.h('label', [
            props.label,
            vue.h('input', {
              type: props.type,
              value: props.modelValue,
              'aria-label': props.label,
              onInput: (value: string) => emit('update:modelValue', value),
            }),
          ]),
    }),
  )
  apps.push(app)
  app.mount(root)
  return { root, props, app }
}
const settle = async () => {
  await Promise.resolve()
  await vue.nextTick()
  await Promise.resolve()
  await vue.nextTick()
}
function deferred() {
  let resolve!: (value: { data: CardFlowReport }) => void
  const promise = new Promise<{ data: CardFlowReport }>((accept) => {
    resolve = accept
  })
  return { promise, resolve }
}
const report = (from = '2026-12', sent = 7): CardFlowReport => ({
  from,
  to: from,
  months: [{ month: from, sent, received: 2 }],
  unknownSentDate: 0,
  unknownReceivedDate: 0,
})
const chart = (root: Node) => descendants(root).find((node) => node.tag === 'chart')
const input = (root: Node, label: string) =>
  descendants(root).find((node) => node.props['aria-label'] === label)!

it('没有管理资格时不显示历史报表，也不请求服务端', async () => {
  const { root } = mount(false)
  await settle()
  expect(axiosInstance.get).not.toHaveBeenCalled()
  expect(visibleText(root)).not.toContain('月度收发趋势')
  expect(chart(root)).toBeUndefined()
})

it('切换呼号清除旧统计和月份，迟到的旧实例响应不能覆盖新实例', async () => {
  const first = deferred()
  const second = deferred()
  vi.mocked(axiosInstance.get)
    .mockReturnValueOnce(first.promise)
    .mockReturnValueOnce(second.promise)
  const { root, props } = mount()
  expect(axiosInstance.get).toHaveBeenNthCalledWith(
    1,
    '/apis/console.api.qsl.halo.run/v1alpha1/instances/station%2Fa/card-flow-report',
    { params: { from: undefined, to: undefined } },
  )
  props.instance.callsignId = 'station/b'
  await vue.nextTick()
  expect(chart(root)).toBeUndefined()
  expect(input(root, '开始月份（UTC）').props.value).toBe('')
  expect(axiosInstance.get).toHaveBeenNthCalledWith(
    2,
    '/apis/console.api.qsl.halo.run/v1alpha1/instances/station%2Fb/card-flow-report',
    { params: { from: undefined, to: undefined } },
  )
  second.resolve({ data: report('2027-01', 3) })
  await settle()
  expect(chart(root)?.props.months).toEqual(report('2027-01', 3).months)
  first.resolve({ data: report('2026-01', 99) })
  await settle()
  expect(chart(root)?.props.months).toEqual(report('2027-01', 3).months)
  expect(input(root, '开始月份（UTC）').props.value).toBe('2027-01')
  expect(input(root, '结束月份（UTC）').props.value).toBe('2027-01')
})

it('失去资格立即隐藏已读统计，未完成请求也不能在失权后回填', async () => {
  const later = deferred()
  vi.mocked(axiosInstance.get)
    .mockResolvedValueOnce({ data: report() })
    .mockReturnValueOnce(later.promise)
  const { root, props } = mount()
  await settle()
  expect(chart(root)?.props.months).toEqual(report().months)
  props.instance.permissions.canManageExistingCards = false
  await vue.nextTick()
  expect(chart(root)).toBeUndefined()
  expect(visibleText(root)).not.toContain('月度收发趋势')
  expect(axiosInstance.get).toHaveBeenCalledTimes(1)
  props.instance.permissions.canManageExistingCards = true
  await vue.nextTick()
  expect(chart(root)).toBeUndefined()
  props.instance.permissions.canManageExistingCards = false
  await vue.nextTick()
  expect(visibleText(root)).not.toContain('月度收发趋势')
  later.resolve({ data: report('2028-01', 88) })
  await settle()
  expect(chart(root)).toBeUndefined()
  expect(axiosInstance.get).toHaveBeenCalledTimes(2)
})

it('已有统计切换呼号后立即清空，读取期间不显示前一呼号的数量', async () => {
  const next = deferred()
  vi.mocked(axiosInstance.get)
    .mockResolvedValueOnce({ data: report() })
    .mockReturnValueOnce(next.promise)
  const { root, props } = mount()
  await settle()
  expect(chart(root)?.props.months).toEqual(report().months)
  props.instance.callsignId = 'station/b'
  await vue.nextTick()
  expect(chart(root)).toBeUndefined()
  expect(visibleText(root)).toContain('正在读取')
  expect(input(root, '开始月份（UTC）').props.value).toBe('')
  next.resolve({ data: report('2027-01', 2) })
  await settle()
  expect(chart(root)?.props.months).toEqual(report('2027-01', 2).months)
})

it('查询失败显示服务错误并清除旧图，不能把失败显示为零；重试可恢复', async () => {
  vi.mocked(axiosInstance.get)
    .mockResolvedValueOnce({ data: report() })
    .mockRejectedValueOnce({
      isAxiosError: true,
      response: { status: 503, data: { message: '统计索引不可用' } },
    })
    .mockResolvedValueOnce({ data: report('2026-12', 0) })
  const { root } = mount()
  await settle()
  const reload = descendants(root).find(
    (node) => node.tag === 'button' && visibleText(node).trim() === '查询',
  )!
  ;(reload.props.onClick as () => void)()
  await settle()
  expect(chart(root)).toBeUndefined()
  expect(visibleText(root)).toContain('读取失败')
  expect(visibleText(root)).toContain('统计索引不可用')
  expect(descendants(root).some((node) => node.props.role === 'alert')).toBe(true)
  const retry = descendants(root).find(
    (node) => node.tag === 'button' && visibleText(node).trim() === '重新读取',
  )!
  ;(retry.props.onClick as () => void)()
  await settle()
  expect(chart(root)?.props.months).toEqual(report('2026-12', 0).months)
  expect(visibleText(root)).not.toContain('统计索引不可用')
})

it('未知日期单独提示，采用服务端月份和计数，不补造图表数据', async () => {
  const value = { ...report(), unknownSentDate: 3, unknownReceivedDate: 4 }
  vi.mocked(axiosInstance.get).mockResolvedValueOnce({ data: value })
  const { root } = mount()
  await settle()
  expect(visibleText(root)).toContain('部分历史记录缺少实际日期')
  expect(visibleText(root)).toContain('3 张次发出记录、4 件收卡记录')
  expect(chart(root)?.props.months).toEqual(value.months)
})
