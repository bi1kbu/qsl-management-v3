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
  const contestValues = vue.ref<Record<string, string>>({})
  const props = vue.reactive({
    disabled: false,
    edition: 'full' as 'standard' | 'full' | 'contest',
    contestRxBand: false,
    automaticTxBand: false,
  })
  const scope = vue.effectScope()
  let mount!: () => Promise<void>
  const modules: Record<string, unknown> = {
    vue: {
      ...vue,
      useModel: (_: object, name: string) => (name === 'contestValues' ? contestValues : form),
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
  scope.run(() => exports.default!.setup(props, { expose() {}, emit() {} }))
  return { form, props, contestValues, mount, stop: () => scope.stop() }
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

it('标准与完整字段共用未保存内容及波段推断', async () => {
  const page = mountAutofill({ ...emptyQso('BI1ABC'), details: { comment: '已有补充资料' } })
  try {
    await page.mount()
    page.props.edition = 'standard'
    page.form.value.freq = '145.5'
    await vue.nextTick()
    expect(page.form.value.band).toBe('2m')
    page.props.edition = 'full'
    await vue.nextTick()
    expect(page.form.value.details?.comment).toBe('已有补充资料')
    expect(page.form.value.freq).toBe('145.5')
  } finally {
    page.stop()
  }
})

it('竞赛仅对预设包含的接收波段生成建议，手动修改会撤销不一致确认', async () => {
  const page = mountAutofill(emptyQso('BI1ABC'))
  try {
    await page.mount()
    page.props.edition = 'contest'
    await vue.nextTick()
    page.contestValues.value.FREQ_RX = '438.5'
    await vue.nextTick()
    expect(page.contestValues.value.BAND_RX).toBeUndefined()
    page.props.contestRxBand = true
    page.contestValues.value.FREQ_RX = '145.5'
    await vue.nextTick()
    expect(page.contestValues.value.BAND_RX).toBe('2m')
    page.form.value.confirmFrequencyConflict = true
    page.contestValues.value.BAND_RX = '20m'
    await vue.nextTick()
    expect(page.form.value.confirmFrequencyConflict).toBe(false)
    expect(page.form.value.details?.bandRx).toBeUndefined()
  } finally {
    page.stop()
  }
})

it('新通联的发射波段只显示频率唯一推断值，历史手填值不参与推断', async () => {
  const page = mountAutofill({ ...emptyQso('BI1ABC'), freq: '14.074', band: '70cm' })
  try {
    page.props.automaticTxBand = true
    await page.mount()
    await vue.nextTick()
    expect(page.form.value.band).toBe('20m')
    page.form.value.freq = '600'
    await vue.nextTick()
    expect(page.form.value.band).toBe('')
  } finally {
    page.stop()
  }
})
