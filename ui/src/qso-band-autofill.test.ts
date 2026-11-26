import { readFileSync } from 'node:fs'
import { ModuleKind, transpileModule } from 'typescript'
import { expect, it } from 'vitest'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import type { QsoInput } from './api'
import { qsoDetailFields } from './qso-details'
import * as optionsApi from './qso-field-options'
import { emptyQso } from './qso-form'

const filename = 'QsoAdditionalFields.vue'
const source = readFileSync(new URL(`./components/${filename}`, import.meta.url), 'utf8')
const script = compileScript(parse(source, { filename }).descriptor, { id: filename })
const compiled = transpileModule(script.content, {
  compilerOptions: { module: ModuleKind.CommonJS },
}).outputText

function mountAutofill(initial: QsoInput) {
  const form = vue.ref(initial)
  const scope = vue.effectScope()
  let mount!: () => Promise<void>
  const modules: Record<string, unknown> = {
    vue: {
      ...vue,
      useModel: () => form,
      onMounted: (fn: typeof mount) => (mount = fn),
    },
    '@halo-dev/components': {},
    '../api': {},
    '../qso-details': { qsoDetailFields },
    './ClockTimePicker.vue': {},
    '../qso-field-options': {
      ...optionsApi,
      getQsoFieldOptions: async () => ({
        bands: [
          { name: '20m', from: '14', to: '14.35' },
          { name: '2m', from: '144', to: '148' },
          { name: '70cm', from: '420', to: '450' },
        ],
      }),
    },
  }
  const exports: { default?: { setup: (props: object, context: object) => void } } = {}
  new Function('require', 'exports', compiled)((name: string) => modules[name], exports)
  scope.run(() => exports.default!.setup({ disabled: false }, { expose() {} }))
  return { form, mount, stop: () => scope.stop() }
}

it('录入中的收发波段各自跟随频率，手填值和重新载入的历史内容保留', async () => {
  const page = mountAutofill({ ...emptyQso('BI1ABC'), freq: '14.074' })
  const { form } = page
  try {
    form.value.details = { freqRx: '438.5' }
    await vue.nextTick()
    await page.mount()
    await vue.nextTick()
    // Options may arrive after typing. Untouched historical fields stay intact.
    expect(form.value.band).toBe('')
    expect(form.value.details?.bandRx).toBe('70cm')

    form.value.freq = '145.5'
    await vue.nextTick()
    expect(form.value.band).toBe('2m')
    form.value.freq = ''
    await vue.nextTick()
    expect(form.value.band).toBe('')

    form.value.band = '20m'
    await vue.nextTick()
    form.value.freq = '438.5'
    await vue.nextTick()
    expect(form.value.band).toBe('20m')
    expect(form.value.details?.bandRx).toBe('70cm')
  } finally {
    page.stop()
  }
})
