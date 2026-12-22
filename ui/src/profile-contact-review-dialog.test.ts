import { readFileSync } from 'node:fs'
import { ModuleKind, ScriptTarget, transpileModule } from 'typescript'
import { expect, it, vi } from 'vitest'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import { postalAddressText } from './postal-address'

it('关闭、跳过或重新获取前确认放弃编辑，Escape 不得先隐藏未保存表单', () => {
  const filename = 'ProfileContactReviewDialog.vue'
  const source = readFileSync(new URL(`./components/${filename}`, import.meta.url), 'utf8')
  const script = compileScript(parse(source, { filename }).descriptor, { id: filename })
  const compiled = transpileModule(script.content, {
    compilerOptions: { module: ModuleKind.CommonJS, target: ScriptTarget.ES2022 },
  }).outputText
  const dirty = vue.ref(false)
  const busy = vue.ref(false)
  const emit = vi.fn()
  const warning = vi.fn<(options: { onConfirm: () => void }) => void>()
  const leaveGuard = vi.fn()
  const dependencies: Record<string, unknown> = {
    vue: { ...vue, onMounted() {} },
    '@halo-dev/components': { Dialog: { warning } },
    './PostalAddressFields.vue': { default: {} },
    '../postal-address': { postalAddressText },
    '../use-unsaved-form': { useUnsavedForm: leaveGuard },
    '../use-profile-contact-review': { useProfileContactReview: () => ({ dirty, busy }) },
  }
  const exports = {} as {
    default: {
      setup: (
        props: object,
        context: object,
      ) => {
        discardThen: (action: () => void) => void
        closeOnEscape: (event: KeyboardEvent) => void
      }
    }
  }
  new Function('require', 'exports', compiled)((name: string) => dependencies[name], exports)
  const page = exports.default.setup(
    { subjects: ['BI1ABC'], cached: new Map(), intervalSeconds: 5 },
    { emit, expose() {} },
  )
  expect(leaveGuard).toHaveBeenCalledWith(dirty, busy)
  const nextAction = vi.fn()
  page.discardThen(nextAction)
  expect(nextAction).toHaveBeenCalledOnce()

  dirty.value = true
  page.discardThen(nextAction)
  expect(nextAction).toHaveBeenCalledOnce()
  warning.mock.lastCall![0].onConfirm()
  expect(nextAction).toHaveBeenCalledTimes(2)

  const event = { stopImmediatePropagation: vi.fn() } as unknown as KeyboardEvent
  page.closeOnEscape(event)
  expect(event.stopImmediatePropagation).toHaveBeenCalledOnce()
  expect(emit).not.toHaveBeenCalled()
  warning.mock.lastCall![0].onConfirm()
  expect(emit).toHaveBeenCalledWith('close')

  busy.value = true
  warning.mockClear()
  page.discardThen(nextAction)
  expect(warning).not.toHaveBeenCalled()
  expect(nextAction).toHaveBeenCalledTimes(2)
})
