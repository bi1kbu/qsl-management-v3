import {
  cloneVNode,
  createRenderer,
  defineComponent,
  h,
  nextTick,
  ref,
  watch,
  type VNode,
} from 'vue'
import { createMemoryHistory, createRouter, RouterView, useRoute } from 'vue-router'
import { afterEach, expect, it, vi } from 'vitest'
import { auditContextRouteKey } from './audit-query'
import { preferredInstanceId, rememberInstanceId } from './instance-preference'
import { useInstanceRouteScope } from './use-instance-route-scope'
import { useUnsavedForm } from './use-unsaved-form'

const confirm = vi.hoisted(() => vi.fn())
vi.mock('@halo-dev/components', () => ({
  Dialog: {
    warning: (options: { onConfirm: () => void; onCancel: () => void }) => {
      confirm() ? options.onConfirm() : options.onCancel()
    },
  },
}))

// 无浏览器测试仍挂载真实 RouterView，让路由组件的离开/更新守卫按实际顺序执行。
interface HostNode {
  parent: HostNode | null
  children: HostNode[]
  text: string
}
const node = (text = ''): HostNode => ({ parent: null, children: [], text })
const renderedText = (parent: HostNode): string =>
  parent.text + parent.children.map(renderedText).join('')
const renderer = createRenderer<HostNode, HostNode>({
  patchProp() {},
  insert(child, parent) {
    child.parent = parent
    parent.children.push(child)
  },
  remove(child) {
    if (child.parent) child.parent.children = child.parent.children.filter((item) => item !== child)
  },
  createElement: () => node(),
  createText: node,
  createComment: node,
  setText(child, text) {
    child.text = text
  },
  setElementText(child, text) {
    child.text = text
  },
  parentNode: (child) => child.parent,
  nextSibling: () => null,
})

const cleanups: (() => void)[] = []
afterEach(() => {
  cleanups.splice(0).forEach((cleanup) => cleanup())
  vi.useRealTimers()
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
  confirm.mockReset()
})

function browserCookie(initial = '') {
  let lastWrite = ''
  return {
    get cookie() {
      return 'another=unrelated; ' + (lastWrite ? lastWrite.split(';')[0] : initial)
    },
    set cookie(value: string) {
      lastWrite = value
    },
    lastWrite: () => lastWrite,
  }
}

async function setup(
  initial: string,
  options?: {
    station: string[]
    cards?: string[]
    document?: ReturnType<typeof browserCookie>
  },
) {
  vi.stubGlobal('window', new EventTarget())
  const cookie = options?.document ?? browserCookie()
  if (options) vi.stubGlobal('document', cookie)
  const station = ref(options?.station ?? [])
  const cards = ref(options?.cards ?? [])
  const dirty = ref(false)
  const saving = ref(false)
  const validated = ref<string>()
  const invalidInstances = new Set<string>()
  const contextLoads: string[] = []
  let scope!: ReturnType<typeof useInstanceRouteScope>
  let updateDraft: (value: string) => void
  const layout = defineComponent({
    setup() {
      const route = useRoute()
      scope = useInstanceRouteScope(
        validated,
        options &&
          (() =>
            preferredInstanceId(route.meta.qslInstance === 'cards' ? cards.value : station.value)),
      )
      // 与 InstanceLayout 一样，URL 提交时同步清空上下文，读取完成后才挂载业务页。
      // 补参期间保留已验证身份，但不挂载无实例地址的业务组件。
      watch(
        [() => scope.normalizing.value, () => auditContextRouteKey(route)],
        ([normalizing], _, onCleanup) => {
          if (normalizing) return
          validated.value = undefined
          const id = route.query.callsignId
          if (typeof id !== 'string' || !id) return
          contextLoads.push(id)
          let active = true
          onCleanup(() => (active = false))
          void Promise.resolve().then(() => {
            if (active) {
              validated.value = invalidInstances.has(id) ? undefined : id
              if (options && validated.value) rememberInstanceId(validated.value)
            }
          })
        },
        { immediate: true, flush: 'sync' },
      )
      return () =>
        h('section', [
          scope.normalizing.value
            ? h('p', '正在切换呼号实例')
            : scope.failure.value
              ? h('p', scope.failure.value)
              : validated.value
                ? h(
                    RouterView,
                    {},
                    {
                      default: ({ Component }: { Component?: VNode }) =>
                        Component
                          ? cloneVNode(Component, {
                              key: `${route.query.callsignId}:${route.path}`,
                            })
                          : null,
                    },
                  )
                : h('p', '先选择呼号实例'),
        ])
    },
  })
  const editor = defineComponent({
    setup() {
      useUnsavedForm(dirty, saving)
      const draft = ref('')
      updateDraft = (value) => (draft.value = value)
      return () => h('div', draft.value)
    },
  })
  const history = createMemoryHistory()
  const router = createRouter({
    history,
    routes: [
      {
        path: '/qsl-contacts',
        component: layout,
        meta: { qslInstance: 'station' },
        children: [
          { path: '', component: { render: () => h('div') } },
          { path: 'new', component: editor },
          { path: 'records', component: { render: () => h('div') } },
          { path: 'records/:qsoId/edit', component: editor },
        ],
      },
      {
        path: '/qsl-cards',
        component: layout,
        meta: { qslInstance: options?.cards ? 'cards' : 'station' },
        children: [
          { path: '', component: { render: () => h('div') } },
          { path: 'create', component: editor },
          { path: 'stock/:designId', component: editor },
          { path: 'records/:cardId', component: { render: () => h('div') } },
          { path: 'records/:cardId/edit', component: editor },
        ],
      },
      {
        path: '/qsl-callsign',
        component: layout,
        meta: { qslInstance: 'station' },
        children: [
          { path: '', component: { render: () => h('div') } },
          { path: 'profile', component: editor },
        ],
      },
      { path: '/qsl-team', component: { render: () => h('div') } },
    ],
  })
  // Halo 2.23.2 原生进度守卫：新导航覆盖 timer，只在 afterEach 清理当前 timer。
  const progress = ref(false)
  let timer: ReturnType<typeof setTimeout> | null = null
  router.beforeEach(() => {
    timer = setTimeout(() => {
      progress.value = true
      timer = null
    }, 200)
  })
  router.afterEach(() => {
    if (timer) {
      clearTimeout(timer)
      timer = null
    } else {
      progress.value = false
    }
  })
  await router.push(initial)
  await router.isReady()
  const layoutMounted = ref(true)
  const app = renderer.createApp({
    render: () => (layoutMounted.value ? h(RouterView) : h('div')),
  })
  app.use(router)
  const root = node()
  app.mount(root)
  await nextTick()
  await nextTick()
  let mounted = true
  const unmount = () => {
    if (mounted) app.unmount()
    mounted = false
  }
  cleanups.push(unmount)
  const settleAt = async (expected: string) => {
    await settleUntil(
      () => router.currentRoute.value.fullPath === expected && !scope.normalizing.value,
      () => `当前地址：${router.currentRoute.value.fullPath}；目标：${expected}`,
    )
    await nextTick()
    expect(router.currentRoute.value.fullPath).toBe(expected)
  }
  const navigate = async (target: string, expected = target) => {
    await router.push(target)
    await settleAt(expected)
  }
  return {
    router,
    dirty,
    saving,
    validated,
    invalidInstances,
    contextLoads,
    cookie,
    station,
    cards,
    progress,
    navigate,
    settleAt,
    unmountLayout: () => (layoutMounted.value = false),
    text: () => renderedText(root),
    writeDraft: (value: string) => updateDraft(value),
    scope: () => scope,
  }
}

// 只推进 Vue/Router 的微任务；时间推进仅用于断言宿主的 200ms 延迟计时器。
async function settleUntil(done: () => boolean, detail?: () => string) {
  for (let turn = 0; turn < 100 && !done(); turn++) await nextTick()
  expect(done(), detail?.()).toBe(true)
}

function navigationGate() {
  let release!: () => void
  const pending = new Promise<void>((resolve) => (release = resolve))
  return { pending, release }
}

it.each([
  ['/qsl-contacts?callsignId=A', '/qsl-contacts/records'],
  ['/qsl-contacts/records?callsignId=A', '/qsl-contacts/records?page=2#latest'],
  ['/qsl-contacts/records?callsignId=A', '/qsl-cards/create'],
])('侧栏从 %s 到 %s 补实例后 Halo 2.23.2 顶部进度条结束', async (initial, target) => {
  vi.useFakeTimers()
  const { router, progress, navigate, contextLoads } = await setup(initial)
  const resolved = router.resolve(target)
  const expected = router.resolve({
    path: resolved.path,
    query: { ...resolved.query, callsignId: 'A' },
    hash: resolved.hash,
  }).fullPath
  await navigate(target, expected)
  await vi.advanceTimersByTimeAsync(250)
  expect(progress.value).toBe(false)
  expect(contextLoads).toEqual(['A', 'A'])
})

it('静态侧栏导航补实例 query 时，脏表单只确认一次；取消保留当前内容', async () => {
  const { router, dirty, navigate, text, writeDraft } = await setup(
    '/qsl-contacts/new?callsignId=A',
  )
  writeDraft('尚未保存的备注')
  dirty.value = true
  confirm.mockReturnValueOnce(false)
  await navigate('/qsl-contacts/records', '/qsl-contacts/new?callsignId=A')
  expect(router.currentRoute.value.fullPath).toBe('/qsl-contacts/new?callsignId=A')
  expect(text()).toContain('尚未保存的备注')
  expect(confirm).toHaveBeenCalledTimes(1)
  confirm.mockReturnValue(true)
  await navigate('/qsl-contacts/records', '/qsl-contacts/records?callsignId=A')
  expect(router.currentRoute.value.fullPath).toBe('/qsl-contacts/records?callsignId=A')
  expect(confirm).toHaveBeenCalledTimes(2)
})

it('后退恢复初始未选实例总览，前进恢复同一实例', async () => {
  const { router, navigate } = await setup('/qsl-contacts')
  await navigate('/qsl-contacts?callsignId=A')
  await navigate('/qsl-contacts/new?callsignId=A')
  const go = async (delta: number) => {
    const navigated = new Promise<void>((resolve) => {
      const stop = router.afterEach(() => {
        stop()
        resolve()
      })
    })
    router.go(delta)
    await navigated
    await nextTick()
  }
  await go(-2)
  expect(router.currentRoute.value.fullPath).toBe('/qsl-contacts')
  await go(1)
  expect(router.currentRoute.value.fullPath).toBe('/qsl-contacts?callsignId=A')
})

it('跨实例模块延续已验证实例，取消脏表单导航仍停在原页', async () => {
  const { router, dirty, navigate, text, writeDraft } = await setup(
    '/qsl-contacts/new?callsignId=A',
  )
  writeDraft('尚未保存的跨模块备注')
  dirty.value = true
  confirm.mockReturnValueOnce(false)
  await navigate('/qsl-callsign/profile', '/qsl-contacts/new?callsignId=A')
  expect(router.currentRoute.value.fullPath).toBe('/qsl-contacts/new?callsignId=A')
  expect(text()).toContain('尚未保存的跨模块备注')
  expect(confirm).toHaveBeenCalledTimes(1)
  confirm.mockReturnValue(true)
  await navigate('/qsl-callsign/profile', '/qsl-callsign/profile?callsignId=A')
  expect(router.currentRoute.value.fullPath).toBe('/qsl-callsign/profile?callsignId=A')
  expect(confirm).toHaveBeenCalledTimes(2)
  dirty.value = false
  await navigate('/qsl-contacts/records?callsignId=B&page=2')
  expect(router.currentRoute.value.fullPath).toBe('/qsl-contacts/records?callsignId=B&page=2')
})

it('不向团队页面传播实例，未经验证的实例也不传播', async () => {
  const { router, invalidInstances, navigate } = await setup('/qsl-contacts?callsignId=A')
  await navigate('/qsl-team')
  expect(router.currentRoute.value.fullPath).toBe('/qsl-team')
  invalidInstances.add('unknown')
  await navigate('/qsl-contacts?callsignId=unknown')
  await navigate('/qsl-callsign/profile')
  expect(router.currentRoute.value.fullPath).toBe('/qsl-callsign/profile')
})

it('显式指定目标实例时不覆盖目标 query 和 hash', async () => {
  const { navigate, contextLoads } = await setup('/qsl-contacts?callsignId=A')
  await navigate('/qsl-cards?callsignId=B&page=2#stock')
  expect(contextLoads).toEqual(['A', 'B'])
})

it('目标显式清空实例时保留空值，不重新继承当前实例', async () => {
  const { navigate } = await setup('/qsl-contacts?callsignId=A')
  await navigate('/qsl-cards?callsignId=')
})

it('无参页面等待候选读取后自动进入唯一实例并记住选择', async () => {
  const { station, settleAt, contextLoads, cookie } = await setup(
    '/qsl-contacts/records?page=2#latest',
    {
      station: [],
    },
  )
  expect(contextLoads).toEqual([])
  station.value = ['A']
  await settleAt('/qsl-contacts/records?page=2&callsignId=A#latest')
  expect(contextLoads).toEqual(['A'])
  expect(cookie.lastWrite()).toBe(
    'qsl-management-instance=A; Path=/console; Max-Age=31536000; SameSite=Lax',
  )
})

it('离开业务区再进入和重新打开无参页面时，从可用候选恢复 Cookie 中的选择', async () => {
  const document = browserCookie()
  const first = await setup('/qsl-contacts?callsignId=B', { station: ['A', 'B'], document })
  await first.navigate('/qsl-team')
  await first.navigate('/qsl-callsign/profile', '/qsl-callsign/profile?callsignId=B')
  const reopened = await setup('/qsl-contacts', { station: ['A', 'B'], document })
  await reopened.settleAt('/qsl-contacts?callsignId=B')
  expect(reopened.contextLoads).toEqual(['B'])
})

it('跳过无权或无效的 Cookie 值，保留显式查询；跨权限范围使用目标的唯一候选', async () => {
  const { navigate, contextLoads, cookie } = await setup('/qsl-contacts', {
    station: ['A', 'B'],
    cards: ['C'],
    document: browserCookie('qsl-management-instance=revoked'),
  })
  expect(contextLoads).toEqual([])
  await navigate('/qsl-contacts/records?callsignId=')
  await navigate('/qsl-contacts/records?callsignId=A')
  expect(cookie.cookie).toContain('qsl-management-instance=A')
  await navigate('/qsl-cards', '/qsl-cards?callsignId=C')
  expect(contextLoads).toEqual(['A', 'C'])
})

it('上下文的验证身份与来源 URL 不一致时不传播实例', async () => {
  const { navigate, validated } = await setup('/qsl-contacts?callsignId=A')
  validated.value = 'B'
  await navigate('/qsl-cards')
})

it('补参替换当前历史记录，后退不会停在中间无实例地址', async () => {
  const { router, navigate, settleAt } = await setup('/qsl-contacts?callsignId=A')
  await navigate('/qsl-cards/create', '/qsl-cards/create?callsignId=A')
  router.back()
  await settleAt('/qsl-contacts?callsignId=A')
  router.forward()
  await settleAt('/qsl-cards/create?callsignId=A')
})

it('重复点击当前同页侧栏不增加历史，后退直接回到上一业务页面', async () => {
  const { router, navigate, settleAt } = await setup('/qsl-contacts?callsignId=A')
  await navigate('/qsl-contacts/records?callsignId=A')
  await navigate('/qsl-contacts/records', '/qsl-contacts/records?callsignId=A')
  router.back()
  await settleAt('/qsl-contacts?callsignId=A')
})

it('快速导航时旧地址的补参不能覆盖新的显式实例和目标页面', async () => {
  const { router, navigate, settleAt } = await setup('/qsl-contacts?callsignId=A')
  let latestNavigation: ReturnType<typeof router.push> | undefined
  const stop = router.afterEach((to) => {
    if (to.fullPath !== '/qsl-contacts/records') return
    stop()
    latestNavigation = router.push('/qsl-cards?callsignId=B')
  })
  await router.push('/qsl-contacts/records')
  await latestNavigation
  await settleAt('/qsl-cards?callsignId=B')
  await navigate('/qsl-callsign/profile', '/qsl-callsign/profile?callsignId=B')
})

it('快速连续点击无实例侧栏时保留已验证实例，最终停在最新目标', async () => {
  const { router, settleAt } = await setup('/qsl-contacts?callsignId=A')
  let latestNavigation: ReturnType<typeof router.push> | undefined
  const stop = router.afterEach((to) => {
    if (to.fullPath !== '/qsl-contacts/records') return
    stop()
    latestNavigation = router.push('/qsl-cards/create')
  })
  await router.push('/qsl-contacts/records')
  await latestNavigation
  await settleAt('/qsl-cards/create?callsignId=A')
})

it('旧补参在等待中的新导航之前被取消时，新目标仍延续已验证实例', async () => {
  const { router, settleAt } = await setup('/qsl-contacts?callsignId=A')
  const oldEntered = navigationGate()
  const oldContinue = navigationGate()
  const oldFinished = navigationGate()
  const nextEntered = navigationGate()
  const nextContinue = navigationGate()
  router.beforeResolve((to) => {
    if (to.fullPath !== '/qsl-contacts/records?callsignId=A') return
    oldEntered.release()
    return oldContinue.pending
  })
  router.beforeEach((to) => {
    if (to.fullPath !== '/qsl-contacts/new') return
    nextEntered.release()
    return nextContinue.pending
  })
  router.afterEach((to) => {
    if (to.fullPath === '/qsl-contacts/records?callsignId=A') oldFinished.release()
  })
  await router.push('/qsl-contacts/records')
  await oldEntered.pending
  const latestNavigation = router.push('/qsl-contacts/new')
  await nextEntered.pending
  oldContinue.release()
  await oldFinished.pending
  await nextTick()
  await nextTick()
  nextContinue.release()
  await latestNavigation
  await settleAt('/qsl-contacts/new?callsignId=A')
})

it('补参等待期间新导航抛错后停止加载，并能完成原目标', async () => {
  const { router, scope, settleAt } = await setup('/qsl-contacts?callsignId=A')
  const nextEntered = navigationGate()
  const nextContinue = navigationGate()
  router.beforeResolve(async (to) => {
    if (to.path !== '/qsl-cards/create') return
    nextEntered.release()
    await nextContinue.pending
    throw new Error('新目标暂不可用')
  })
  let latestNavigation: Promise<unknown> | undefined
  const stop = router.afterEach((to) => {
    if (to.fullPath !== '/qsl-contacts/records') return
    stop()
    latestNavigation = router.push('/qsl-cards/create').catch((error: unknown) => error)
  })
  await router.push('/qsl-contacts/records')
  await nextEntered.pending
  nextContinue.release()
  await latestNavigation
  await settleUntil(() => !scope().normalizing.value)
  if (scope().failure.value) await scope().retry()
  await settleAt('/qsl-contacts/records?callsignId=A')
})

it.each(['取消', '抛错'])('补参导航%s时显示失败，人工重试可完成原目标', async (mode) => {
  const { router, scope, text, settleAt } = await setup('/qsl-contacts?callsignId=A')
  const stop = router.beforeEach((to) => {
    if (to.path !== '/qsl-contacts/records' || to.query.callsignId !== 'A') return
    if (mode === '抛错') throw new Error('导航目标读取失败')
    return false
  })
  await router.push('/qsl-contacts/records')
  await settleUntil(() => Boolean(scope().failure.value) && !scope().normalizing.value)
  await nextTick()
  expect(router.currentRoute.value.fullPath).toBe('/qsl-contacts/records')
  expect(text()).toContain(scope().failure.value)
  stop()
  await scope().retry()
  await settleAt('/qsl-contacts/records?callsignId=A')
  expect(scope().failure.value).toBeUndefined()
})

it('补参失败后导航到新页面会清除旧错误，旧重试不能改写新页面', async () => {
  const { router, scope, navigate } = await setup('/qsl-contacts?callsignId=A')
  const stop = router.beforeEach((to) =>
    to.path === '/qsl-contacts/records' && to.query.callsignId === 'A' ? false : undefined,
  )
  await router.push('/qsl-contacts/records')
  await settleUntil(() => Boolean(scope().failure.value) && !scope().normalizing.value)
  stop()
  await navigate('/qsl-cards?callsignId=B')
  expect(scope().failure.value).toBeUndefined()
  await scope().retry()
  expect(router.currentRoute.value.fullPath).toBe('/qsl-cards?callsignId=B')
})

it('布局卸载取消尚未执行的补参，之后的导航不再保留旧实例', async () => {
  const { router, unmountLayout } = await setup('/qsl-contacts?callsignId=A')
  router.afterEach((to) => {
    if (to.fullPath === '/qsl-contacts/records') unmountLayout()
  })
  await router.push('/qsl-contacts/records')
  await nextTick()
  await nextTick()
  expect(router.currentRoute.value.fullPath).toBe('/qsl-contacts/records')
  await router.push('/qsl-callsign/profile')
  expect(router.currentRoute.value.fullPath).toBe('/qsl-callsign/profile')
})

it('从通联跨入卡片模块保留实例，切换卡款时保护未保存的批次输入', async () => {
  const { router, dirty, navigate } = await setup('/qsl-contacts/records?callsignId=A')
  await navigate('/qsl-cards/create', '/qsl-cards/create?callsignId=A')
  expect(router.currentRoute.value.fullPath).toBe('/qsl-cards/create?callsignId=A')
  await navigate('/qsl-cards/stock/design-a?callsignId=A')
  dirty.value = true
  confirm.mockReturnValueOnce(false)
  await navigate('/qsl-cards/stock/design-b?callsignId=A', '/qsl-cards/stock/design-a?callsignId=A')
  expect(router.currentRoute.value.params.designId).toBe('design-a')
  confirm.mockReturnValue(true)
  await navigate('/qsl-callsign/profile', '/qsl-callsign/profile?callsignId=A')
  expect(router.currentRoute.value.fullPath).toBe('/qsl-callsign/profile?callsignId=A')
})

it('更换详情中的 QSO ID 也保护未保存输入；提交中不能离开', async () => {
  const { router, dirty, saving, navigate } = await setup(
    '/qsl-contacts/records/first/edit?callsignId=A&page=3',
  )
  dirty.value = true
  confirm.mockReturnValue(false)
  await navigate(
    '/qsl-contacts/records/second/edit?callsignId=A&page=3',
    '/qsl-contacts/records/first/edit?callsignId=A&page=3',
  )
  expect(router.currentRoute.value.params.qsoId).toBe('first')
  dirty.value = false
  saving.value = true
  await navigate('/qsl-team', '/qsl-contacts/records/first/edit?callsignId=A&page=3')
  expect(router.currentRoute.value.params.qsoId).toBe('first')
})

it('卡片编辑切换卡片或实例仍保护输入，保存中禁止回详情', async () => {
  const { router, dirty, saving, navigate } = await setup(
    '/qsl-cards/records/card-a/edit?callsignId=A&page=2',
  )
  dirty.value = true
  confirm.mockReturnValue(false)
  await navigate(
    '/qsl-cards/records/card-b/edit?callsignId=A&page=2',
    '/qsl-cards/records/card-a/edit?callsignId=A&page=2',
  )
  expect(router.currentRoute.value.params.cardId).toBe('card-a')
  await navigate('/qsl-cards?callsignId=B', '/qsl-cards/records/card-a/edit?callsignId=A&page=2')
  expect(router.currentRoute.value.query.callsignId).toBe('A')
  dirty.value = false
  saving.value = true
  await navigate(
    '/qsl-cards/records/card-a?callsignId=A&page=2',
    '/qsl-cards/records/card-a/edit?callsignId=A&page=2',
  )
  expect(router.currentRoute.value.path).toBe('/qsl-cards/records/card-a/edit')
  saving.value = false
  await navigate('/qsl-cards/records/card-a?callsignId=A&page=2')
  expect(router.currentRoute.value.query.page).toBe('2')
})
