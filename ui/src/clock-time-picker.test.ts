import { readFileSync } from 'node:fs'
import { ModuleKind, transpileModule } from 'typescript'
import { expect, it, vi } from 'vitest'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import { renderToString } from 'vue/server-renderer'

const filename = 'ClockTimePicker.vue'
const source = readFileSync(new URL(`./components/${filename}`, import.meta.url), 'utf8')
const { descriptor } = parse(source, { filename })
const { content } = compileScript(descriptor, { id: filename, inlineTemplate: true })
const { outputText } = transpileModule(content, {
  compilerOptions: { module: ModuleKind.CommonJS },
})
const exports = {} as { default: vue.Component }
new Function('require', 'exports', outputText)((name: string) => {
  if (name === 'vue') return vue
  throw new Error(`Unexpected dependency ${name}`)
}, exports)

async function renderPicker(minuteOnly: boolean) {
  const controls: Record<string, unknown>[] = []
  const update = vi.fn()
  const app = vue.createSSRApp(exports.default, {
    label: '开始时间（UTC）',
    modelValue: '10:42:37',
    minuteOnly,
    'onUpdate:modelValue': update,
  })
  app.component(
    'FormKit',
    vue.defineComponent({
      setup(_props, { attrs }) {
        controls.push(attrs)
        return () => vue.h('div')
      },
    }),
  )
  await renderToString(app)
  const changeMinutes = controls[0]['onUpdate:modelValue'] as (value: string) => void
  return { controls, update, changeMinutes }
}

it('日志只显示分钟，控件回显不覆盖实时 UTC 的秒数', async () => {
  const { controls, update, changeMinutes } = await renderPicker(true)
  expect(controls).toHaveLength(1)
  expect(controls[0]).toMatchObject({ type: 'time', step: '60', 'model-value': '10:42' })
  changeMinutes('10:42')
  expect(update).not.toHaveBeenCalled()
  changeMinutes('10:43')
  expect(update).toHaveBeenCalledExactlyOnceWith('10:43')
})

it('允许录入秒的表单在修改分钟时保留选择的秒数', async () => {
  const { controls, update, changeMinutes } = await renderPicker(false)
  expect(controls[1]).toMatchObject({ type: 'select', label: '秒（选填）', 'model-value': '37' })
  changeMinutes('10:43')
  expect(update).toHaveBeenCalledExactlyOnceWith('10:43:37')
})
