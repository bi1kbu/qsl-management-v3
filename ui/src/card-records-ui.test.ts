import { readFileSync } from 'node:fs'
import * as tableOrder from './table-order'
import * as vue from 'vue'
import { renderToString } from 'vue/server-renderer'
import { compileScript, parse } from 'vue/compiler-sfc'
import { ModuleKind, transpileModule } from 'typescript'
import { expect, it, vi } from 'vitest'
import type { CardListItem } from './card-api'
import {
  electronicAttemptStatus,
  electronicCardStatus,
  isElectronicCard,
  type ElectronicCardRecord,
} from './card-records-api'
import * as presentation from './card-presentation'
import { cardFiltersFromQuery, cardFiltersQuery, cardListQuery } from './card-navigation'
import { useListExpansion } from './use-list-expansion'
import { eqslItemLabels } from './eqsl-delivery-api'
import * as timeDisplay from './time-display'

function component(file: string, dependencies: Record<string, unknown>) {
  const source = readFileSync(new URL(`./${file}.vue`, import.meta.url), 'utf8')
  const script = compileScript(parse(source, { filename: file }).descriptor, {
    id: file,
    inlineTemplate: true,
  })
  const compiled = transpileModule(script.content, {
    compilerOptions: { module: ModuleKind.CommonJS },
  }).outputText
  const exports = {} as { default: vue.Component }
  new Function('require', 'exports', compiled)((name: string) => {
    if (name === 'vue') return vue
    if (name in dependencies) return dependencies[name]
    if (name.endsWith('.vue')) return { default: vue.defineComponent(() => () => null) }
    if (name === '../table-order') return tableOrder
    throw new Error(`Unexpected render dependency ${name}`)
  }, exports)
  return exports.default
}
const identity: CardListItem['identity'] = {
  calls: ['TEST1'],
  stationCallsigns: ['TEST2'],
  activities: [{ activityId: 'activity-a', activityName: '合成活动' }],
  occasion: null,
  qso: { qsoDate: '2026-11-24', timeOn: '01:02', band: '20m', mode: 'CW' },
  qsoDateRange: null,
  exchange: null,
}
const paper: CardListItem = {
  cardId: 'paper-a',
  callsignId: 'radio-a',
  type: 'QSL',
  version: 1,
  cardDesignId: 'design-a',
  designName: '纸质模板',
  stage: 'MADE',
  voiding: null,
  released: false,
  deleted: false,
  qsoCount: 1,
  createdBy: 'operator',
  createdAt: '2026-11-24T00:00:00Z',
  updatedBy: 'operator',
  updatedAt: '2026-11-24T00:00:00Z',
  auditPending: false,
  production: null,
  delivery: 'UNPACKED',
  identity,
}
const electronic: ElectronicCardRecord = {
  cardId: 'electronic-a',
  callsignId: 'radio-a',
  qsoId: 'qso-a',
  createdBy: 'operator',
  createdAt: '2026-11-24T00:00:00Z',
  auditPending: false,
  identity: { ...identity, activities: [{ activityId: 'activity-e', activityName: '电子活动' }] },
  electronic: {
    sent: true,
    lastAttempt: 'UNKNOWN',
    acceptedAt: '2026-11-24T00:00:00Z',
    voided: false,
    templateName: '电子模板',
  },
}

it('混排纸质、电子与眼球卡走各自状态和活动分支，电子详情保留列表筛选', async () => {
  const links: unknown[] = []
  const RouterLink = vue.defineComponent({
    props: ['to'],
    setup(props, { slots }) {
      links.push(props.to)
      return () => vue.h('a', slots.default?.())
    },
  })
  const eyeball: CardListItem = {
    ...paper,
    cardId: 'eyeball-a',
    type: 'EYEBALL_OFFLINE',
    qsoCount: 0,
    delivery: 'HANDED_OVER',
    identity: {
      ...identity,
      activities: [],
      qso: null,
      occasion: '合成面交',
      exchange: { exchangeDate: '2026-11-24', exchangeTime: null },
    },
  }
  const table = component('components/CardTable', {
    'vue-router': {
      RouterLink,
      useRoute: () => ({ query: { deliveryForm: 'ELECTRONIC', keyword: 'TEST', page: '3' } }),
    },
    '../card-records-api': { electronicAttemptStatus, electronicCardStatus, isElectronicCard },
    '../card-navigation': { cardListQuery },
    '../card-presentation': presentation,
    '../use-time-display': { useTimeDisplay: () => ({ timeZone: vue.ref('UTC') }) },
    '../use-list-expansion': {
      useListExpansion: (source: vue.WatchSource<unknown>) => {
        const state = useListExpansion(source)
        state.toggle('electronic-a')
        return state
      },
    },
  })
  const html = await renderToString(
    vue.createSSRApp({
      render: () =>
        vue.h(
          table,
          { items: [paper, electronic, eyeball], page: 3 },
          {
            expanded: ({ card }: { card: { cardId: string } }) =>
              vue.h('span', `expanded-${card.cardId}`),
          },
        ),
    }),
  )
  expect(html).toContain('纸质 QSL 卡 · 1 条 QSO')
  expect(html).toContain('电子 QSL 卡 · 1 条 QSO')
  expect(html).toContain('场合 · 合成面交')
  expect(html).toContain('电子活动')
  expect(html).toContain('已发卡（eQSL）')
  expect(html).toContain('最近一次发送结果未知')
  expect(html).toContain('expanded-electronic-a')
  expect(html).not.toContain('expanded-paper-a')
  expect(links).toContainEqual({
    name: 'QslEqslCardDetail',
    params: { cardId: 'electronic-a' },
    query: { callsignId: 'radio-a', page: 3, deliveryForm: 'ELECTRONIC', keyword: 'TEST' },
  })
  expect(links).toContainEqual(
    expect.objectContaining({ name: 'QslCardDetail', params: { cardId: 'paper-a' } }),
  )
})

it.each(['PAPER', 'ELECTRONIC'])(
  '详情返回仍保留%s及页码与组合筛选，不带跨实例对象',
  (deliveryForm) => {
    expect(
      cardListQuery({
        deliveryForm,
        page: '4',
        keyword: 'TEST',
        stage: 'MADE',
        pending: 'true',
        cardId: 'discard-card',
        callsignId: 'discard-scope',
      }),
    ).toEqual({ deliveryForm, page: '4', keyword: 'TEST', stage: 'MADE', pending: 'true' })
    expect(cardListQuery({ deliveryForm: ['PAPER', 'ELECTRONIC'] })).toEqual({ page: undefined })
  },
)

it.each([false, true])('暂不发纸质卡提示与恢复操作不限制电子卡，恢复待完成=%s', async (pending) => {
  const buttons: {
    route?: { name?: string }
    disabled?: boolean
    onClick?: () => unknown
  }[] = []
  const VButton = vue.defineComponent({
    props: ['route', 'disabled', 'onClick'],
    setup(props, { slots }) {
      buttons.push(props)
      return () => vue.h('button', slots.default?.())
    },
  })
  const VCard = vue.defineComponent({
    setup(_props, { slots }) {
      return () => vue.h('section', [slots.actions?.(), slots.default?.()])
    },
  })
  const VAlert = vue.defineComponent({
    props: ['title', 'description'],
    setup(props, { slots }) {
      return () => vue.h('aside', [props.title, props.description, slots.actions?.()])
    },
  })
  const qso = {
    qsoId: 'qso-a',
    cardSuppressed: true,
    cardSuppressionPending: pending,
    deleted: false,
    auditPending: false,
    referencePending: false,
  }
  const warning = vi.fn()
  const success = vi.fn()
  const allowCard = vi.fn().mockResolvedValue({ ...qso, cardSuppressed: false })
  const QsoActions = component('components/QsoActions', {
    '@halo-dev/components': { VButton, VAlert, Dialog: { warning }, Toast: { success } },
    '../qso-query-api': { qsoQueryApi: { allowCard } },
    '../request-failure': { writeFailure: vi.fn() },
  })
  const page = component('views/QsoDetail', {
    '@halo-dev/components': { VButton, VCard },
    '../components/QsoActions.vue': { default: QsoActions },
    'vue-router': { useRoute: () => ({ params: { qsoId: 'qso-a' }, query: {} }) },
    '../api': { api: { qso: vi.fn().mockResolvedValue(qso) } },
    '../qso-form': { qsoToForm: () => ({}) },
    '../use-scoped-request': {
      useScopedRequest: () => ({
        data: vue.ref(qso),
        loading: vue.ref(false),
        failure: vue.ref(),
        run: vi.fn(),
      }),
    },
    '../use-unsaved-form': { useUnsavedForm: () => {} },
  })
  const html = await renderToString(
    vue.createSSRApp(page, {
      instance: {
        callsignId: 'radio-a',
        blocked: false,
        permissions: { p03Operate: true, p03Manage: true, p02Operate: false },
      },
    }),
  )
  expect(buttons.find((button) => button.route?.name === 'QslEqslBuild')?.disabled).toBe(false)
  expect(buttons.find((button) => button.route?.name === 'QslCardCreate')?.disabled).toBe(true)
  expect(html).toContain('为此通联创建纸质 QSL 卡片')
  expect(html).toContain(pending ? '恢复纸质发卡资格尚待完成' : '此通联暂不发纸质卡')
  expect(html).toContain('电子卡可照常办理')
  expect(html).not.toContain('此通联暂不能申请或新建QSL卡片')
  await buttons.find((button) => !button.route && button.onClick)?.onClick?.()
  if (!pending) {
    const confirmation = warning.mock.calls[0][0]
    expect(confirmation.title).toBe('取消这条通联的“暂不发纸质卡”？')
    expect(confirmation.confirmText).toBe('恢复纸质发卡资格')
    expect(confirmation.description).toContain('纸质QSL卡片')
    await confirmation.onConfirm()
  } else {
    expect(warning).not.toHaveBeenCalled()
  }
  expect(allowCard).toHaveBeenCalledWith('radio-a', qso)
  expect(success).toHaveBeenCalledWith('已恢复纸质发卡资格。')
})

it.each([true, false])(
  '只读已发电子卡不把隐藏历史误报为未发送，服务端已隐藏=%s',
  async (redacted) => {
    const buttons: { route?: { name?: string; query?: object } }[] = []
    const VButton = vue.defineComponent({
      props: ['route', 'disabled'],
      setup(props, { slots }) {
        buttons.push(props)
        return () => vue.h('button', slots.default?.())
      },
    })
    const VCard = vue.defineComponent({
      setup(_props, { slots }) {
        return () => vue.h('section', [slots.actions?.(), slots.default?.()])
      },
    })
    const card = {
      cardId: 'electronic-a',
      qso: {
        stationCallsign: 'TEST1',
        call: 'TEST2',
        qsoDate: '2026-11-24',
        timeOn: '01:02',
        band: '20m',
        mode: 'CW',
      },
      currentSnapshot: {
        imageTemplateName: '合成模板',
        image: { url: '/synthetic.png', unavailableReason: null },
      },
      createdBy: 'operator',
      createdAt: '2026-11-24T00:00:00Z',
      voided: false,
      auditPending: false,
      canSend: false,
      canRebuild: false,
      canVoid: false,
      attempts: [
        {
          attemptId: 'attempt-a',
          state: 'ACCEPTED',
          startedAt: '2026-11-24T00:00:00Z',
          recipientAddress: 'private@example.invalid',
          subject: 'private-subject',
          body: 'private-body',
        },
      ],
    }
    const page = component('views/EqslCardDetail', {
      '@halo-dev/components': { VButton, VCard },
      'vue-router': {
        useRoute: () => ({
          params: { cardId: 'electronic-a' },
          query: { deliveryForm: 'ELECTRONIC', page: '4', keyword: 'TEST' },
        }),
        useRouter: () => ({}),
      },
      '../api': {},
      '../eqsl-delivery-api': { eqslItemLabels },
      '../use-scoped-request': {
        useScopedRequest: () => ({
          data: vue.ref({ ...card, attempts: redacted ? [] : card.attempts }),
          loading: vue.ref(false),
          failure: vue.ref(),
          run: vi.fn(),
        }),
      },
      '../use-unsaved-form': { useUnsavedForm: () => {} },
      '../submission': { createSubmission: () => ({}) },
      '../received-card-api': {},
      '../time-display': timeDisplay,
      '../use-time-display': { useTimeDisplay: () => ({ timeZone: vue.ref('UTC') }) },
      '../card-navigation': { cardListQuery },
    })
    const html = await renderToString(
      vue.createSSRApp(page, {
        instance: {
          callsignId: 'radio-a',
          blocked: false,
          permissions: {
            p03Operate: false,
            p03Manage: false,
            canContinueCards: false,
            canManageExistingCards: false,
          },
        },
      }),
    )
    expect(html).toContain('合成模板')
    expect(html).toContain('发送记录需操作权限')
    expect(html).not.toContain('尚无发送尝试')
    expect(html).not.toContain('private@example.invalid')
    expect(html).not.toContain('private-subject')
    expect(html).not.toContain('private-body')
    expect(buttons).toContainEqual(
      expect.objectContaining({
        route: {
          name: 'QslEqslRecords',
          query: { callsignId: 'radio-a', deliveryForm: 'ELECTRONIC', page: '4', keyword: 'TEST' },
        },
      }),
    )
  },
)

it.each(['PAPER', 'ELECTRONIC'] as const)(
  '列表始终读取所属菜单的 %s 卡片，并显示适用的操作',
  async (deliveryForm) => {
    const origin = deliveryForm === 'PAPER' ? 'QslCardRecords' : 'QslEqslRecords'
    const list = vi.fn()
    const buttons: unknown[] = []
    const VButton = vue.defineComponent({
      props: ['route'],
      setup(props, { slots }) {
        buttons.push(props.route)
        return () => vue.h('button', slots.default?.())
      },
    })
    const section = vue.defineComponent({
      setup(_props, { slots }) {
        return () => vue.h('section', [slots.header?.(), slots.default?.()])
      },
    })
    const records = component('views/CardRecords', {
      '@halo-dev/components': { VButton, VCard: section, VAlert: section, VEmpty: section },
      'vue-router': {
        useRoute: () => ({
          query: { deliveryForm: 'PAPER', cardDesignId: 'design-a', keyword: 'TEST' },
        }),
        useRouter: () => ({ push: vi.fn() }),
      },
      '../components/ListCardHeader.vue': { default: section },
      '../components/ListFilterBar.vue': { default: section },
      '../card-navigation': { cardFiltersFromQuery, cardFiltersQuery },
      '../card-records-api': { cardRecordsApi: { list }, isElectronicCard },
      '../time-display': timeDisplay,
      '../use-time-display': { useTimeDisplay: () => ({ timeZone: vue.ref('UTC') }) },
      '../use-scoped-request': {
        useScopedRequest: () => ({
          data: vue.ref(),
          loading: vue.ref(false),
          failure: vue.ref(),
          clear: vi.fn(),
          run: (load: () => unknown) => load(),
        }),
      },
    })
    const app = vue.createSSRApp(records, {
      deliveryForm,
      instance: {
        callsign: 'TEST',
        callsignId: 'radio-a',
        permissions: { p03Operate: true, viewDeletedCards: true },
      },
    })
    app.component(
      'FormKit',
      vue.defineComponent({
        props: ['label'],
        setup: (props) => () => vue.h('label', props.label),
      }),
    )
    const html = await renderToString(app)
    const physical = deliveryForm === 'PAPER'
    expect(list).toHaveBeenCalledWith(
      'radio-a',
      1,
      physical ? { keyword: 'TEST', cardDesignId: 'design-a' } : { keyword: 'TEST' },
      { deliveryForm, deleted: false, pending: false },
    )
    expect(buttons).toContainEqual(
      expect.objectContaining({
        name: origin,
        query: expect.objectContaining({ pending: 'true' }),
      }),
    )
    if (physical) {
      expect(html).toContain('卡款编号')
      expect(html).toContain('创建纸质 QSL 卡')
      expect(html).not.toContain('制作电子卡')
    } else {
      expect(html).toContain('制作电子卡')
      expect(html).not.toContain('卡款编号')
      expect(html).not.toContain('已软删除')
      expect(html).not.toContain('创建纸质 QSL 卡')
    }
  },
)
