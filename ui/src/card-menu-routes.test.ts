import { expect, it, vi } from 'vitest'
import { createMemoryHistory, createRouter, type RouteRecordRaw } from 'vue-router'
import plugin from './index'

vi.mock('@halo-dev/ui-shared', () => ({ definePlugin: (value: unknown) => value }))
vi.mock('@halo-dev/components', () => ({ IconBookRead: {}, IconTeam: {} }))

const routes = plugin.routes!.flatMap((entry) => ('route' in entry ? [entry.route] : []))
const paper = routes.find((route) => route.name === 'QslCards')!
const electronic = routes.find((route) => route.name === 'QslEqsl')!
const team = routes.find((route) => route.name === 'QslTeam')!
const eyeball = routes.find((route) => route.name === 'QslEyeballSection')!
const received = routes.find((route) => route.name === 'QslReceivedSection')!
const placeholder = { render: () => null }

function withoutViews(route: RouteRecordRaw): RouteRecordRaw {
  if (route.redirect) return route
  const { path, name, meta, beforeEnter } = route
  return {
    path,
    name,
    meta,
    beforeEnter,
    component: placeholder,
    children: route.children?.map(withoutViews) ?? [],
  }
}

it('实体卡片和电子卡片是同组一级入口，二级菜单分别归入办理范围', () => {
  expect(paper.meta).toMatchObject({ menu: { name: '实体卡片', group: 'QSL管理' } })
  expect(electronic.meta).toMatchObject({ menu: { name: '电子卡片', group: 'QSL管理' } })
  expect(paper.meta!.qslInstance).toBe(electronic.meta!.qslInstance)
  expect(paper.meta!.permissions).toEqual(electronic.meta!.permissions)
  expect(paper.children!.flatMap((route) => (route.meta?.menu ? [route.name] : []))).toEqual([
    'QslCardRecordsSection',
    'QslStockSection',
    'QslApplicationsSection',
    'QslCardCreate',
    'QslParcelCreate',
    'QslParcelsSection',
  ])
  expect(electronic.children!.flatMap((route) => (route.meta?.menu ? [route.name] : []))).toEqual([
    'QslEqslRecordsSection',
    'QslEqslBuild',
    'QslEqslSend',
    'QslEqslTemplatesSection',
    'QslEqslMailTemplatesSection',
  ])
})

it('眼球换卡和收卡管理直接打开登记列表，旧地址保留实例、记录和查询条件', async () => {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [paper, eyeball, received].map(withoutViews),
  })
  for (const [section, title, oldPath, list, detail, create] of [
    [eyeball, '眼球换卡', 'eyeball', 'QslEyeballExchanges', 'QslEyeballDetail', 'QslEyeballCreate'],
    [
      received,
      '收卡管理',
      'received',
      'QslReceivedItems',
      'QslReceivedDetail',
      'QslReceivedCreate',
    ],
  ] as const) {
    expect(section.meta).toMatchObject({
      menu: { name: title, group: 'QSL管理' },
      qslInstance: paper.meta!.qslInstance,
      permissions: paper.meta!.permissions,
    })
    expect(router.resolve(section.path).name).toBe(list)
    const query = '?callsignId=radio-a&page=2'
    for (const [suffix, target] of [
      ['', list],
      ['/row-a', detail],
      ['/new', create],
    ]) {
      await router.push(`/qsl-cards/${oldPath}${suffix}${query}`)
      expect(router.currentRoute.value.name).toBe(target)
      expect(router.currentRoute.value.fullPath).toBe(`${section.path}${suffix}${query}`)
      expect(router.currentRoute.value.matched[0]?.name).toBe(section.name)
    }
  }
})

it('电子卡旧书签解析到电子分组，保留实例、资源和列表页码', async () => {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [paper, electronic].map(withoutViews),
  })
  for (const [path, name] of [
    ['eqsl-cards/card-a', 'QslEqslCardDetail'],
    ['eqsl-send/task-a', 'QslEqslTask'],
    ['eqsl-templates/new', 'QslEqslTemplateCreate'],
    ['eqsl-mail-templates/template-a', 'QslEqslMailTemplateEdit'],
  ]) {
    await router.push(`/qsl-cards/${path}?callsignId=radio-a`)
    const resolved = router.currentRoute.value
    expect(resolved.name).toBe(name)
    expect(resolved.matched[0]?.name).toBe('QslEqsl')
    expect(resolved.query.callsignId).toBe('radio-a')
    expect(resolved.path).toMatch(/^\/qsl-eqsl\//)
  }
  await router.push('/qsl-cards/records?deliveryForm=ELECTRONIC&callsignId=radio-a&page=2')
  expect(router.currentRoute.value.fullPath).toBe('/qsl-eqsl/records?callsignId=radio-a&page=2')
  expect(router.resolve('/qsl-cards/records?callsignId=radio-a').name).toBe('QslCardRecords')
})

it('QRZ 设置归团队管理，电子卡旧地址可跳转', async () => {
  const route = team.children?.find((child) => child.name === 'QslQrzSettings')
  expect(route?.meta).toMatchObject({
    permissions: ['plugin:qsl-management:site-governance'],
    menu: { name: 'QRZ邮箱查询设置' },
  })
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [paper, electronic, team].map(withoutViews),
  })
  for (const path of ['/qsl-cards/eqsl-qrz-settings', '/qsl-eqsl/qrz-settings']) {
    await router.push(path)
    expect(router.currentRoute.value.path).toBe('/qsl-team/qrz-settings')
  }
})
