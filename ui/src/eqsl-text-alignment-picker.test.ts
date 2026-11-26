import { readFileSync } from 'node:fs'
import * as vue from 'vue'
import { renderToString } from 'vue/server-renderer'
import { compileScript, parse } from 'vue/compiler-sfc'
import { ModuleKind, transpileModule } from 'typescript'
import { expect, it, vi } from 'vitest'
import type { EqslTextBox } from './eqsl-template-api'

const filename = 'EqslTextAlignmentPicker.vue'
const source = readFileSync(new URL(`./components/${filename}`, import.meta.url), 'utf8')
const script = compileScript(parse(source, { filename }).descriptor, {
  id: filename,
  inlineTemplate: true,
})
const compiled = transpileModule(script.content, {
  compilerOptions: { module: ModuleKind.CommonJS },
}).outputText
type Alignment = Pick<EqslTextBox, 'alignment' | 'verticalAlignment'>

async function renderPicker(props: Alignment & { disabled?: boolean }) {
  const buttons: Record<string, unknown>[] = []
  const change = vi.fn()
  const exports = {} as { default: vue.Component }
  const VButton = vue.defineComponent({
    props: ['type', 'disabled'],
    setup(buttonProps, { attrs, slots }) {
      buttons.push({ ...attrs, ...buttonProps })
      return () => vue.h('button', { ...attrs, disabled: buttonProps.disabled }, slots.icon?.())
    },
  })
  const vTooltip = {
    getSSRProps: (binding: { value: string }) => ({ 'data-tooltip': binding.value }),
  }
  new Function('require', 'exports', compiled)((name: string) => {
    if (name === 'vue') return vue
    if (name === '@halo-dev/components') return { VButton, vTooltip }
    throw new Error(`Unexpected alignment dependency ${name}`)
  }, exports)
  const html = await renderToString(
    vue.createSSRApp({ render: () => vue.h(exports.default, { ...props, onChange: change }) }),
  )
  return { html, buttons, change }
}

const choices = [
  ['LEFT', 'TOP', '左上对齐'],
  ['CENTER', 'TOP', '顶部居中'],
  ['RIGHT', 'TOP', '右上对齐'],
  ['LEFT', 'MIDDLE', '左侧居中'],
  ['CENTER', 'MIDDLE', '水平垂直居中'],
  ['RIGHT', 'MIDDLE', '右侧居中'],
  ['LEFT', 'BOTTOM', '左下对齐'],
  ['CENTER', 'BOTTOM', '底部居中'],
  ['RIGHT', 'BOTTOM', '右下对齐'],
] as const

it.each(choices)(
  '九宫格显示单一选中项及对应的提示：%s/%s',
  async (alignment, verticalAlignment, label) => {
    const { html, buttons } = await renderPicker({ alignment, verticalAlignment })
    expect(buttons).toHaveLength(9)
    expect(buttons.filter((button) => button['aria-checked'])).toEqual([
      expect.objectContaining({ 'aria-label': label, tabindex: 0, type: 'secondary' }),
    ])
    expect(buttons.filter((button) => button.tabindex === 0)).toHaveLength(1)
    expect(html).toContain(`当前：${label}`)
    for (const [, , name] of choices) expect(html).toContain(`data-tooltip="${name}"`)
    expect(html.match(/aria-hidden="true"/g)).toHaveLength(9)
  },
)

it('旧模板缺省垂直字段时显示靠上，读取或点击当前项不补写字段', async () => {
  const old: Alignment = { alignment: 'RIGHT' }
  const { html, buttons, change } = await renderPicker(old)
  expect(html).toContain('当前：右上对齐')
  ;(buttons[2]?.onClick as () => void)()
  expect(change).not.toHaveBeenCalled()
  expect(old).toEqual({ alignment: 'RIGHT' })
})

it('点击九宫格一次提交完整横纵方向，禁用时不提交变化', async () => {
  const { buttons, change } = await renderPicker({ alignment: 'LEFT' })
  for (let index = 1; index < choices.length; index++) {
    const choice = choices[index]!
    ;(buttons[index]?.onClick as () => void)()
    expect(change).toHaveBeenLastCalledWith({ alignment: choice[0], verticalAlignment: choice[1] })
  }
  const disabled = await renderPicker({
    alignment: 'CENTER',
    verticalAlignment: 'MIDDLE',
    disabled: true,
  })
  expect(disabled.buttons.every((button) => button.disabled)).toBe(true)
  ;(disabled.buttons[8]?.onClick as () => void)()
  expect(disabled.change).not.toHaveBeenCalled()
})

it.each([
  ['ArrowRight', 0, 1],
  ['ArrowLeft', 0, 2],
  ['ArrowDown', 0, 3],
  ['ArrowUp', 0, 6],
  ['Home', 4, 0],
  ['End', 4, 8],
] as const)('键盘 %s 按九宫格位置选择并转移焦点', async (key, from, to) => {
  const start = choices[from]
  const target = choices[to]
  const { buttons, change } = await renderPicker({
    alignment: start[0],
    verticalAlignment: start[1],
  })
  const focus = vi.fn()
  const querySelector = vi.fn(() => ({ focus }))
  const preventDefault = vi.fn()
  ;(buttons[from]?.onKeydown as (event: unknown) => void)({
    key,
    preventDefault,
    currentTarget: { closest: () => ({ querySelector }) },
  })
  expect(change).toHaveBeenCalledWith({ alignment: target[0], verticalAlignment: target[1] })
  expect(querySelector).toHaveBeenCalledWith(`[data-alignment-index="${to}"]`)
  expect(focus).toHaveBeenCalledOnce()
  expect(preventDefault).toHaveBeenCalledOnce()
})
