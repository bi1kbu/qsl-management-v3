import { readFileSync } from 'node:fs'
import { ModuleKind, transpileModule } from 'typescript'
import { expect, it } from 'vitest'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import { renderToString } from 'vue/server-renderer'
import * as activityLayout from './activity-field-layout'
import * as activityDefaults from './activity-form-defaults'
import * as contestFields from './contest-entry-fields'
import * as presetForm from './contest-preset-form'
import * as power from './power'
import { emptyQso } from './qso-form'

const empty = () => null
const modules: Record<string, unknown> = {
  vue,
  '@halo-dev/components': {
    VCard: vue.defineComponent({
      setup:
        (_, { slots }) =>
        () =>
          vue.h('section', slots.default?.()),
    }),
    VButton: empty,
  },
  '../api': {},
  '../activity-field-layout': activityLayout,
  '../activity-form-defaults': activityDefaults,
  '../contest-entry-fields': contestFields,
  '../contest-preset-form': presetForm,
  '../power': power,
  './QsoReferenceField.vue': { default: empty },
  './QsoAdditionalFields.vue': { default: empty },
  './QsoCoreField.vue': {
    default: vue.defineComponent({
      props: { fieldKey: String },
      setup: (props) => () => vue.h('input', { 'data-field': props.fieldKey }),
    }),
  },
}
function compileComponent(filename: string) {
  const source = readFileSync(new URL(`./components/${filename}`, import.meta.url), 'utf8')
  const { descriptor } = parse(source, { filename })
  const { content } = compileScript(descriptor, { id: filename, inlineTemplate: true })
  const { outputText } = transpileModule(content, {
    compilerOptions: { module: ModuleKind.CommonJS },
  })
  const exports = {} as { default: vue.Component }
  new Function('require', 'exports', outputText)((name: string) => modules[name], exports)
  return exports
}

modules['./QsoModeInput.vue'] = compileComponent('QsoModeInput.vue')
modules['./QsoPowerField.vue'] = compileComponent('QsoPowerField.vue')
modules['./QsoContestFields.vue'] = compileComponent('QsoContestFields.vue')
const formComponent = compileComponent('QsoFieldsForm.vue').default

it.each(['standard', 'contest', 'full'] as const)(
  '在 %s 录入中分开呈现瓦数与功率档位，并保留活动数字候选',
  async (edition) => {
    const app = vue.createSSRApp(formComponent, {
      modelValue: { ...emptyQso('BY1BJ'), txPwr: '2.5', rxPwr: 'L' },
      contestValues: { TX_PWR: '2.5', RX_PWR: 'L' },
      activityCandidates: { powers: ['10'], cities: [], gridsquares: [], feedlines: [] },
      contestFields: ['TX_PWR', 'RX_PWR'].map((adifKey) => ({
        adifKey,
        name: `${adifKey}（W）`,
        type: 'NUMBER',
        required: false,
      })),
      disabled: false,
      newEntry: true,
      edition,
    })
    app.component(
      'FormKit',
      vue.defineComponent({
        props: { label: String, modelValue: String, type: String, options: Array },
        setup: (props) => () =>
          vue.h('input', {
            'aria-label': props.label,
            'data-value': props.modelValue,
            'data-choices': props.options?.map((o) => (o as { value: string }).value).join(','),
          }),
      }),
    )
    const html = await renderToString(app)
    expect(html).toContain('data-value="2.5"')
    expect(html).toContain('data-value="W" data-choices="W,H,M,L"')
    expect(html).toContain('data-value="L" data-choices="W,H,M,L"')
    expect(html).toContain('data-choices=",10"')
    expect(html).not.toContain('RX_PWR（W）')
  },
)

it('联想候选使用内置目录，子模式仅显示所选模式对应的值', async () => {
  const { default: input } = compileComponent('QsoModeInput.vue')
  const modeCatalog = { SSB: ['LSB', 'USB'], MFSK: ['FT4'], CW: [] }
  const render = (parentMode?: string) => {
    const app = vue.createSSRApp(input, {
      modeCatalog,
      parentMode,
      modelValue: '',
      disabled: false,
    })
    app.component('FormKit', empty)
    return renderToString(app)
  }
  const modes = await render()
  expect(modes).toContain('value="SSB"')
  expect(modes).toContain('value="MFSK"')
  expect(modes).not.toContain('value="USB"')
  const submodes = await render(' ssb ')
  expect(submodes).toContain('value="USB"')
  expect(submodes).toContain('value="LSB"')
  expect(submodes).not.toContain('value="FT4"')
  expect(await render('CW')).not.toContain('<datalist')
})

it('活动预设的行和比例决定录入页的基础字段布局', async () => {
  const fields = [
    { adifKey: 'CALL', row: 2, width: '1' },
    { adifKey: 'QSO_DATE', row: 1, width: '1/2' },
    { adifKey: 'TIME_ON', row: 1, width: '1/2' },
    { adifKey: 'FREQ', row: 3, width: '1/2' },
    { adifKey: 'MODE', row: 3, width: '1/2' },
  ].map((field) => ({ ...field, name: field.adifKey, type: 'SYSTEM', required: true }))
  const app = vue.createSSRApp(formComponent, {
    modelValue: { ...emptyQso('BY1BJ'), band: '20m' },
    disabled: false,
    newEntry: true,
    edition: 'standard',
    contestFields: fields,
  })
  app.component('FormKit', empty)
  const html = await renderToString(app)

  expect([...html.matchAll(/data-field="([^"]+)"/g)].map(([, field]) => field)).toEqual([
    'QSO_DATE',
    'TIME_ON',
    'CALL',
    'FREQ',
    'MODE',
  ])
  expect(html).toMatch(/sm:qsl-col-span-12">(?:<!--\[-->)?<input data-field="CALL"/)
  expect(html).toContain('自动计算波段：20m')
})

it.each(['standard', 'contest', 'full'] as const)(
  '按录入模式显示隐藏字段并选用提交值：%s',
  async (edition) => {
    const fields = [
      {
        adifKey: 'EXCHANGE_GROUP',
        name: '隐藏交换组',
        type: 'TEXT' as const,
        required: false,
        defaultValue: 'A',
        hidden: true,
      },
      { adifKey: 'EXCHANGE_CODE', name: '可见交换编号', type: 'TEXT' as const, required: false },
    ]
    const values = { EXCHANGE_GROUP: 'B', EXCHANGE_CODE: '309' }
    const app = vue.createSSRApp(formComponent, {
      modelValue: emptyQso('BY1BJ'),
      contestValues: values,
      disabled: false,
      newEntry: true,
      edition,
      contestFields: fields,
    })
    app.component(
      'FormKit',
      vue.defineComponent({
        props: { label: String },
        setup: (props) => () => vue.h('input', { 'aria-label': props.label }),
      }),
    )
    const html = await renderToString(app)
    expect(html).toContain('aria-label="可见交换编号"')
    expect(html.includes('aria-label="隐藏交换组"')).toBe(edition === 'full')
    expect(contestFields.submittedEntryValues(fields, values, edition === 'full')).toEqual({
      EXCHANGE_GROUP: edition === 'full' ? 'B' : 'A',
      EXCHANGE_CODE: '309',
    })
  },
)
