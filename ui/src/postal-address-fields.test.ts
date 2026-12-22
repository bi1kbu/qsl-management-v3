import { readFileSync } from 'node:fs'
import { ModuleKind, ScriptTarget, transpileModule } from 'typescript'
import { expect, it, vi } from 'vitest'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import * as postalAddress from './postal-address'

const filename = 'PostalAddressFields.vue'
const source = readFileSync(new URL(`./components/${filename}`, import.meta.url), 'utf8')
const script = compileScript(parse(source, { filename }).descriptor, {
  id: filename,
  inlineTemplate: true,
})
const { outputText } = transpileModule(script.content, {
  compilerOptions: { module: ModuleKind.CommonJS, target: ScriptTarget.ES2022 },
})

class HostNode {
  children: HostNode[] = []
  parent: HostNode | null = null
  props: Record<string, unknown> = {}
  constructor(readonly tag: string) {}
  querySelector(tag: string) {
    return this.children.find((child) => child.tag === tag)
  }
  input(text: string) {
    const onInput = this.props.onInput as (text: string) => void
    onInput(text)
  }
}

const renderer = vue.createRenderer<HostNode, HostNode>({
  createElement: (tag) => new HostNode(tag),
  createText: () => new HostNode('#text'),
  createComment: () => new HostNode('#comment'),
  insert(child, parent, anchor) {
    child.parent = parent
    parent.children.splice(
      anchor ? parent.children.indexOf(anchor) : parent.children.length,
      0,
      child,
    )
  },
  patchProp: (node, key, _, value) => (node.props[key] = value),
  parentNode: (node) => node.parent,
  nextSibling: (node) => node.parent?.children[node.parent.children.indexOf(node) + 1] ?? null,
  remove(node) {
    if (node.parent) node.parent.children = node.parent.children.filter((child) => child !== node)
  },
  setText() {},
  setElementText() {},
})

it.each([false, true])('联想选用和手填只修改当前字段，离开时解绑（英文 %s）', async (english) => {
  const unbind = vi.fn()
  const bind = vi.fn((_country: HostNode, _region: HostNode, _english: boolean) => unbind)
  const dependencies: Record<string, unknown> = {
    vue,
    '@halo-dev/components': { Toast: { warning: vi.fn() } },
    '../postal-address': postalAddress,
    '../../../src/main/resources/static/postal-suggestions.js': { bindPostalSuggestions: bind },
  }
  const exports = {} as { default: vue.Component }
  new Function('require', 'exports', outputText)((name: string) => dependencies[name], exports)
  const address = vue.reactive({
    country: 'CN',
    addressLine1: '原行政区',
    addressLine2: '示例路 12 号',
  })
  const app = renderer.createApp({
    render: () =>
      vue.h(exports.default, {
        ...address,
        english,
        'onUpdate:country': (text: string) => (address.country = text),
        'onUpdate:addressLine1': (text: string) => (address.addressLine1 = text),
        'onUpdate:addressLine2': (text: string) => (address.addressLine2 = text),
      }),
  })
  app.component(
    'FormKit',
    vue.defineComponent({
      props: ['modelValue'],
      emits: ['update:modelValue'],
      setup(props, { emit }) {
        return () =>
          vue.h('input', {
            value: props.modelValue,
            onInput: (value: string) => emit('update:modelValue', value),
          })
      },
    }),
  )
  app.mount(new HostNode('root'))
  try {
    expect(bind).toHaveBeenCalledOnce()
    const [country, region, language] = bind.mock.calls[0]!
    expect(language).toBe(english)
    expect(country.props.delay).toBe(0)
    expect(region.props.delay).toBe(0)
    country.input(english ? 'China' : '中国')
    await vue.nextTick()
    expect(address.addressLine1).toBe('原行政区')
    region.input(english ? 'Beijing' : '北京市')
    await vue.nextTick()
    region.input(address.addressLine1 + ' · 海淀区')
    await vue.nextTick()
    expect(address.country).toBe(english ? 'China' : '中国')
    expect(address.addressLine1).toBe(english ? 'Beijing · 海淀区' : '北京市 · 海淀区')
    expect(address.addressLine2).toBe('示例路 12 号')
    expect(bind).toHaveBeenCalledOnce()
  } finally {
    app.unmount()
  }
  expect(unbind).toHaveBeenCalledOnce()
})
