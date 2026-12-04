import { readFileSync } from 'node:fs'
import { ModuleKind, transpileModule } from 'typescript'
import { afterEach, expect, it, vi } from 'vitest'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import type { api, ReferenceSuggestions } from './api'
import * as equipmentCatalog from './entry-equipment-catalog'

vi.mock('./api', () => ({}))
vi.mock('./reference-api', () => ({}))

const suggest = vi.fn<typeof api.referenceSuggestions>()
const filename = 'QsoReferenceField.vue'
const source = readFileSync(new URL(`./components/${filename}`, import.meta.url), 'utf8')
const { descriptor } = parse(source, { filename })
const { content } = compileScript(descriptor, { id: filename, inlineTemplate: true })
const { outputText } = transpileModule(content, {
  compilerOptions: { module: ModuleKind.CommonJS },
})
const modules: Record<string, unknown> = {
  vue,
  '../api': { api: { referenceSuggestions: suggest } },
  '../entry-equipment-catalog': equipmentCatalog,
}
const exports = {} as { default: vue.Component }
new Function('require', 'exports', outputText)((name: string) => modules[name], exports)

interface Element {
  tag: string
  parent: Element | null
  children: Element[]
  props: Record<string, unknown>
  text: string
}

const element = (tag: string, text = ''): Element => ({
  tag,
  parent: null,
  children: [],
  props: {},
  text,
})
const renderer = vue.createRenderer<Element, Element>({
  patchProp: (node, key, _, value) => (node.props[key] = value),
  insert(child, parent, anchor) {
    child.parent = parent
    const index = anchor ? parent.children.indexOf(anchor) : parent.children.length
    parent.children.splice(index, 0, child)
  },
  remove(child) {
    if (child.parent) child.parent.children = child.parent.children.filter((node) => node !== child)
  },
  createElement: element,
  createText: (text) => element('#text', text),
  createComment: () => element('#comment'),
  setText: (node, text) => (node.text = text),
  setElementText: (node, text) => (node.text = text),
  parentNode: (node) => node.parent,
  nextSibling: (node) => node.parent?.children[node.parent.children.indexOf(node) + 1] ?? null,
})

function descendants(node: Element): Element[] {
  return [node, ...node.children.flatMap(descendants)]
}

function suggestions(subject: string, ...values: string[]): ReferenceSuggestions {
  return {
    subject,
    requiresSubject: false,
    items: values.map((value) => ({ id: value, value, source: 'USED' })),
  }
}

let unmount: (() => void) | undefined
afterEach(() => {
  unmount?.()
  unmount = undefined
  suggest.mockReset()
  vi.useRealTimers()
  vi.unstubAllGlobals()
})

function mountGrid(initialCall = '') {
  vi.useFakeTimers()
  const call = vue.ref(initialCall)
  const value = vue.ref('')
  const root = element('root')
  const app = renderer.createApp({
    render: () =>
      vue.h(exports.default, {
        label: '对方网格',
        field: 'GRID',
        call: call.value,
        subject: '',
        enabled: true,
        disabled: false,
        modelValue: value.value,
        'onUpdate:modelValue': (next: string) => (value.value = next),
      }),
  })
  app.component(
    'FormKit',
    vue.defineComponent({
      inheritAttrs: false,
      setup(_, { attrs }) {
        return () => vue.h('input', attrs)
      },
    }),
  )
  app.mount(root)
  unmount = () => app.unmount()
  return {
    call,
    value,
    focus: root.children[0].props.onFocusin as () => void,
    input: () => descendants(root).find(({ tag }) => tag === 'input')!,
    options: () => descendants(root).filter(({ props }) => props.role === 'option'),
    hasButton: () => descendants(root).some(({ tag }) => tag === 'button'),
  }
}

async function finishDebounce() {
  await vue.nextTick()
  await vi.advanceTimersByTimeAsync(300)
  await vue.nextTick()
}

it('填写对方呼号后，聚焦网格即可看曾用候选，并可按输入继续筛选', async () => {
  const field = mountGrid()
  field.focus()
  await finishDebounce()
  expect(suggest).not.toHaveBeenCalled()
  expect(field.hasButton()).toBe(false)

  suggest.mockResolvedValueOnce(suggestions('BI1ABC', 'OM89', 'ON80'))
  field.call.value = 'BI1ABC'
  await finishDebounce()
  expect(suggest).toHaveBeenLastCalledWith({
    call: 'BI1ABC',
    subject: '',
    field: 'GRID',
    query: '',
  })
  expect(field.input().props).toMatchObject({ role: 'combobox', 'aria-expanded': true })
  expect(field.options()).toHaveLength(2)

  suggest.mockResolvedValueOnce(suggestions('BI1ABC', 'ON80'))
  field.value.value = 'ON'
  await finishDebounce()
  expect(suggest).toHaveBeenLastCalledWith({
    call: 'BI1ABC',
    subject: '',
    field: 'GRID',
    query: 'ON',
  })
  vi.stubGlobal('document', { getElementById: () => null })
  const press = field.input().props.onKeydown as (event: Partial<KeyboardEvent>) => void
  press({ key: 'ArrowDown', preventDefault: vi.fn() })
  press({ key: 'Enter', preventDefault: vi.fn() })
  await vue.nextTick()
  expect(field.value.value).toBe('ON80')
  expect(field.options()).toHaveLength(0)
})

it('更换对方呼号后，迟到的网格候选不会覆盖新呼号的结果', async () => {
  let completePrevious!: (result: ReferenceSuggestions) => void
  suggest.mockImplementationOnce(() => new Promise((resolve) => (completePrevious = resolve)))
  const field = mountGrid('BI1ABC')
  field.focus()
  await finishDebounce()

  field.call.value = 'BI1DEF'
  suggest.mockResolvedValueOnce(suggestions('BI1DEF', 'ON80'))
  await finishDebounce()
  completePrevious(suggestions('BI1ABC', 'OM89', 'OM90'))
  await vue.nextTick()
  expect(field.options()).toHaveLength(1)
  const select = field.options()[0].props.onClick as () => void
  select()
  expect(field.value.value).toBe('ON80')
})
