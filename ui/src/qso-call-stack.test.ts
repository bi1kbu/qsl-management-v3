import { readFileSync } from 'node:fs'
import { ModuleKind, ScriptTarget, transpileModule } from 'typescript'
import { expect, it, vi } from 'vitest'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import { useScopedRequest } from './use-scoped-request'

interface Node {
  parent: Node | null
  children: Node[]
  props: Record<string, unknown>
}
const element = (): Node => ({ parent: null, children: [], props: {} })
const renderer = vue.createRenderer<Node, Node>({
  patchProp: (node, key, _, value) => (node.props[key] = value),
  insert(child, parent, anchor) {
    child.parent = parent
    parent.children.splice(
      anchor ? parent.children.indexOf(anchor) : parent.children.length,
      0,
      child,
    )
  },
  remove(child) {
    if (child.parent) child.parent.children = child.parent.children.filter((item) => item !== child)
  },
  createElement: element,
  createText: element,
  createComment: element,
  setText: () => undefined,
  setElementText: () => undefined,
  parentNode: (node) => node.parent,
  nextSibling: (node) => node.parent?.children[node.parent.children.indexOf(node) + 1] ?? null,
})
const descendants = (node: Node): Node[] => [node, ...node.children.flatMap(descendants)]

it('历史候选填入服务端返回的呼号，手工候选仍按原样填入实际呼号', async () => {
  const filename = 'QsoCallStack.vue'
  const source = readFileSync(new URL(`./components/${filename}`, import.meta.url), 'utf8')
  const { descriptor } = parse(source, { filename })
  const { content } = compileScript(descriptor, { id: filename, inlineTemplate: true })
  const { outputText } = transpileModule(content, {
    compilerOptions: { module: ModuleKind.CommonJS, target: ScriptTarget.ES2022 },
  })
  const suggestions = vi.fn(async () => ['BI1KBU'])
  const select = vi.fn()
  const modules: Record<string, unknown> = {
    vue,
    '@halo-dev/components': {
      VCard: vue.defineComponent({
        setup:
          (_, { slots }) =>
          () =>
            vue.h('section', slots.default?.()),
      }),
      VButton: 'button',
    },
    '../api': { api: { callsignSuggestions: suggestions } },
    '../use-scoped-request': { useScopedRequest },
    './ListCardHeader.vue': { default: () => null },
  }
  const exports = {} as { default: vue.Component }
  new Function('require', 'exports', outputText)((name: string) => modules[name], exports)
  const root = element()
  const app = renderer.createApp({
    render: () =>
      vue.h(exports.default, {
        callsignId: 'scope-a',
        disabled: false,
        modelValue: ['BI1KBU/P'],
        onSelect: select,
      }),
  })
  app.component('FormKit', () => vue.h('input'))

  vi.useFakeTimers()
  try {
    app.mount(root)
    await vi.advanceTimersByTimeAsync(200)
    await vue.nextTick()
    expect(suggestions).toHaveBeenCalledWith('scope-a', 'BI1KBU/P')
    function choose(label: string) {
      const button = descendants(root).find((node) => node.props['aria-label'] === label)
      const click = button?.props.onClick as (() => void) | undefined
      expect(click).toBeTypeOf('function')
      click?.()
    }
    choose('填入历史呼号 BI1KBU')
    choose('按原样填入 BI1KBU/P')
    expect(select.mock.calls).toEqual([
      [0, 'BI1KBU'],
      [0, 'BI1KBU/P'],
    ])
  } finally {
    app.unmount()
    vi.useRealTimers()
  }
})
