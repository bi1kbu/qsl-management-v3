import { createRenderer, defineComponent, h, nextTick, ref } from 'vue'
import { createMemoryHistory, createRouter, RouterView } from 'vue-router'
import { afterEach, expect, it, vi } from 'vitest'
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
}
const node = (): HostNode => ({ parent: null, children: [] })
const renderer = createRenderer<HostNode, HostNode>({
  patchProp() {},
  insert(child, parent) {
    child.parent = parent
    parent.children.push(child)
  },
  remove(child) {
    if (child.parent) child.parent.children = child.parent.children.filter((item) => item !== child)
  },
  createElement: node,
  createText: node,
  createComment: node,
  setText() {},
  setElementText() {},
  parentNode: (child) => child.parent,
  nextSibling: () => null,
})

const cleanups: (() => void)[] = []
afterEach(() => {
  cleanups.splice(0).forEach((cleanup) => cleanup())
  vi.unstubAllGlobals()
  confirm.mockReset()
})

async function setup(initial: string) {
  vi.stubGlobal('window', new EventTarget())
  const dirty = ref(false)
  const saving = ref(false)
  const validated = ref(true)
  const layout = defineComponent({
    setup() {
      useInstanceRouteScope(validated)
      return () => h(RouterView)
    },
  })
  const editor = defineComponent({
    setup() {
      useUnsavedForm(dirty, saving)
      return () => h('div')
    },
  })
  const history = createMemoryHistory()
  const router = createRouter({
    history,
    routes: [
      {
        path: '/qsl-contacts',
        component: layout,
        meta: { qslInstance: true },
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
        meta: { qslInstance: true },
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
        meta: { qslInstance: true },
        children: [
          { path: '', component: { render: () => h('div') } },
          { path: 'profile', component: editor },
        ],
      },
      { path: '/qsl-team', component: { render: () => h('div') } },
    ],
  })
  await router.push(initial)
  await router.isReady()
  const app = renderer.createApp({ render: () => h(RouterView) })
  app.use(router)
  app.mount(node())
  await nextTick()
  cleanups.push(() => app.unmount())
  return { router, dirty, saving, validated }
}

it('静态侧栏导航补实例 query 时，脏表单只确认一次；取消保留当前内容', async () => {
  const { router, dirty } = await setup('/qsl-contacts/new?callsignId=A')
  dirty.value = true
  confirm.mockReturnValueOnce(false)
  await router.push('/qsl-contacts/records')
  expect(router.currentRoute.value.fullPath).toBe('/qsl-contacts/new?callsignId=A')
  confirm.mockReturnValue(true)
  await router.push('/qsl-contacts/records')
  expect(router.currentRoute.value.fullPath).toBe('/qsl-contacts/records?callsignId=A')
  expect(confirm).toHaveBeenCalledTimes(2)
})

it('后退恢复初始未选实例总览，前进恢复同一实例', async () => {
  const { router } = await setup('/qsl-contacts')
  await router.push('/qsl-contacts?callsignId=A')
  await router.push('/qsl-contacts/new?callsignId=A')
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
  const { router, dirty } = await setup('/qsl-contacts/new?callsignId=A')
  dirty.value = true
  confirm.mockReturnValueOnce(false)
  await router.push('/qsl-callsign/profile')
  expect(router.currentRoute.value.fullPath).toBe('/qsl-contacts/new?callsignId=A')
  confirm.mockReturnValue(true)
  await router.push('/qsl-callsign/profile')
  expect(router.currentRoute.value.fullPath).toBe('/qsl-callsign/profile?callsignId=A')
  expect(confirm).toHaveBeenCalledTimes(2)
  dirty.value = false
  await router.push('/qsl-contacts/records?callsignId=B&page=2')
  expect(router.currentRoute.value.fullPath).toBe('/qsl-contacts/records?callsignId=B&page=2')
})

it('不向团队页面传播实例，未经验证的实例也不传播', async () => {
  const { router, validated } = await setup('/qsl-contacts?callsignId=A')
  await router.push('/qsl-team')
  expect(router.currentRoute.value.fullPath).toBe('/qsl-team')
  await router.push('/qsl-contacts?callsignId=unknown')
  validated.value = false
  await router.push('/qsl-callsign/profile')
  expect(router.currentRoute.value.fullPath).toBe('/qsl-callsign/profile')
})

it('从通联跨入卡片模块保留实例，切换卡款时保护未保存的批次输入', async () => {
  const { router, dirty } = await setup('/qsl-contacts/records?callsignId=A')
  await router.push('/qsl-cards/create')
  expect(router.currentRoute.value.fullPath).toBe('/qsl-cards/create?callsignId=A')
  await router.push('/qsl-cards/stock/design-a?callsignId=A')
  dirty.value = true
  confirm.mockReturnValueOnce(false)
  await router.push('/qsl-cards/stock/design-b?callsignId=A')
  expect(router.currentRoute.value.params.designId).toBe('design-a')
  confirm.mockReturnValue(true)
  await router.push('/qsl-callsign/profile')
  expect(router.currentRoute.value.fullPath).toBe('/qsl-callsign/profile?callsignId=A')
})

it('更换详情中的 QSO ID 也保护未保存输入；提交中不能离开', async () => {
  const { router, dirty, saving } = await setup(
    '/qsl-contacts/records/first/edit?callsignId=A&page=3',
  )
  dirty.value = true
  confirm.mockReturnValue(false)
  await router.push('/qsl-contacts/records/second/edit?callsignId=A&page=3')
  expect(router.currentRoute.value.params.qsoId).toBe('first')
  dirty.value = false
  saving.value = true
  await router.push('/qsl-team')
  expect(router.currentRoute.value.params.qsoId).toBe('first')
})

it('卡片编辑切换卡片或实例仍保护输入，保存中禁止回详情', async () => {
  const { router, dirty, saving } = await setup(
    '/qsl-cards/records/card-a/edit?callsignId=A&page=2',
  )
  dirty.value = true
  confirm.mockReturnValue(false)
  await router.push('/qsl-cards/records/card-b/edit?callsignId=A&page=2')
  expect(router.currentRoute.value.params.cardId).toBe('card-a')
  await router.push('/qsl-cards?callsignId=B')
  expect(router.currentRoute.value.query.callsignId).toBe('A')
  dirty.value = false
  saving.value = true
  await router.push('/qsl-cards/records/card-a?callsignId=A&page=2')
  expect(router.currentRoute.value.path).toBe('/qsl-cards/records/card-a/edit')
  saving.value = false
  await router.push('/qsl-cards/records/card-a?callsignId=A&page=2')
  expect(router.currentRoute.value.query.page).toBe('2')
})
