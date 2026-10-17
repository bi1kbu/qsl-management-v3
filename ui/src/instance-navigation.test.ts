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
  const layout = defineComponent({
    setup() {
      useInstanceRouteScope(ref(true))
      return () => h(RouterView)
    },
  })
  const editor = defineComponent({
    setup() {
      useUnsavedForm(dirty, ref(false))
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
        children: [
          { path: '', component: { render: () => h('div') } },
          { path: 'new', component: editor },
          { path: 'records', component: { render: () => h('div') } },
        ],
      },
    ],
  })
  await router.push(initial)
  await router.isReady()
  const app = renderer.createApp({ render: () => h(RouterView) })
  app.use(router)
  app.mount(node())
  await nextTick()
  cleanups.push(() => app.unmount())
  return { router, dirty }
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
