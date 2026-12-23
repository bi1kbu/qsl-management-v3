import { expect, it, vi } from 'vitest'
import { createMemoryHistory, createRouter, type RouteRecordRaw } from 'vue-router'
import plugin from './index'

vi.mock('@halo-dev/ui-shared', () => ({ definePlugin: (value: unknown) => value }))
vi.mock('@halo-dev/components', () => ({ IconBookRead: {}, IconSettings: {}, IconTeam: {} }))

const routes = plugin.routes!.flatMap((entry) => ('route' in entry ? [entry.route] : []))
const paper = routes.find((route) => route.name === 'QslCards')!
const electronic = routes.find((route) => route.name === 'QslEqsl')!
const team = routes.find((route) => route.name === 'QslTeam')!
const systemSettings = routes.find((route) => route.name === 'QslSystemSettings')!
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
    'QslPaperMail',
    'QslPrintTools',
  ])
  expect(paper.children!.find((route) => route.name === 'QslPrintTools')?.meta).toMatchObject({
    menu: { name: '打印工具' },
    permissions: ['plugin:qsl-management-v3:print'],
  })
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
    await router.push(section.path)
    expect(router.currentRoute.value.name).toBe(list)
    const query = '?callsignId=radio-a&page=2'
    for (const [suffix, target] of [
      ['', list],
      ['/row-a', detail],
      ['/new', create],
    ]) {
      await router.push(`/qsl-cards/${oldPath}${suffix}${query}`)
      expect(router.currentRoute.value.name).toBe(target)
      expect(router.currentRoute.value.fullPath).toBe(
        `${section.path}${section === eyeball ? '/create' : ''}${suffix}${query}`,
      )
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

it('全站设置集中在控制台的系统设置，并沿用站点治理权限', () => {
  const permissions = ['plugin:qsl-management-v3:site-governance']
  expect(plugin.routes).toContainEqual({ parentName: 'Root', route: systemSettings })
  expect(systemSettings.meta).toMatchObject({
    permissions,
    menu: { name: '系统设置', group: '业余无线电管理系统' },
  })
  expect(systemSettings.children?.filter(({ meta }) => meta?.menu)).toMatchObject([
    { name: 'QslBackup', meta: { permissions, menu: { name: '备份与恢复' } } },
    { name: 'QslReferenceDataTransfer', meta: { permissions, menu: { name: '导入与导出' } } },
    { name: 'QslV2Migration', meta: { permissions, menu: { name: '2.x 数据迁移' } } },
    { name: 'QslQrzSettings', meta: { permissions, menu: { name: 'QRZ邮箱查询设置' } } },
    { name: 'QslEqslFonts', meta: { permissions, menu: { name: '电子卡字体' } } },
    { name: 'QslPaperMailSiteSettings', meta: { permissions, menu: { name: '纸卡自动通知' } } },
    { name: 'QslTelemetrySettings', meta: { permissions, menu: { name: '用户体验改善计划' } } },
    { name: 'QslSharedContestPresets', meta: { permissions, menu: { name: '共享竞赛预设' } } },
  ])
  expect(team.children?.filter(({ meta }) => meta?.menu).map(({ name }) => name)).toEqual([
    'QslInstanceManagement',
    'QslTeamGrants',
    'QslProfileClaimReviews',
    'QslTeamMail',
  ])
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [team, systemSettings].map(withoutViews),
  })
  const overview = router.resolve('/qsl-system-settings')
  expect(overview.name).toBe('QslSystemSettingsOverview')
  expect(overview.meta.permissions).toEqual(permissions)
  const transfer = router.resolve('/qsl-system-settings/data-transfer')
  expect(transfer.name).toBe('QslReferenceDataTransfer')
  expect(transfer.meta.permissions).toEqual(permissions)
  const fonts = router.resolve('/qsl-system-settings/eqsl-fonts')
  expect(fonts.name).toBe('QslEqslFonts')
  expect(fonts.meta.permissions).toEqual(permissions)
  const paperMail = router.resolve('/qsl-system-settings/paper-mail')
  expect(paperMail.name).toBe('QslPaperMailSiteSettings')
  expect(paperMail.meta.permissions).toEqual(permissions)
  expect(router.resolve('/qsl-team/assignment').name).toBe('QslCallsignAssignment')
  expect(router.resolve('/qsl-team/mail')).toMatchObject({
    name: 'QslTeamMail',
    meta: {
      permissions: ['plugin:qsl-management-v3:mail-send'],
      qslInstance: false,
      menu: { name: '邮件发送', priority: 40 },
    },
  })
})

it('团队与电子卡的旧设置链接跳转到系统设置，保留查询参数和锚点', async () => {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [paper, electronic, team, systemSettings].map(withoutViews),
  })
  for (const [path, destination] of [
    ['/qsl-team/backup', 'backup'],
    ['/qsl-team/v2-migration', 'v2-migration'],
    ['/qsl-team/qrz-settings', 'qrz-settings'],
    ['/qsl-cards/eqsl-qrz-settings', 'qrz-settings'],
    ['/qsl-eqsl/qrz-settings', 'qrz-settings'],
  ]) {
    const suffix = '?source=bookmark#form'
    await router.push(`${path}${suffix}`)
    expect(router.currentRoute.value.fullPath).toBe(`/qsl-system-settings/${destination}${suffix}`)
    expect(router.currentRoute.value.meta.permissions).toEqual([
      'plugin:qsl-management-v3:site-governance',
    ])
  }
})

it('眼球换卡提供预制发卡并复用卡片、申请和包裹页面', () => {
  const menuRoutes = eyeball.children!.filter((entry) => entry.meta?.menu)
  expect(menuRoutes.map((entry) => entry.meta?.menu)).toMatchObject([
    { name: '换卡活动' },
    { name: '线上换卡审核' },
    { name: '创建眼球卡' },
    { name: '预制与发卡' },
    { name: '制卡签发' },
    { name: '卡片打包' },
    { name: '包裹投递' },
  ])
  for (const name of [
    'QslEyeballApplicationsSection',
    'QslEyeballProductionSection',
    'QslEyeballParcelsSection',
  ]) {
    expect(menuRoutes.find((entry) => entry.name === name)?.children?.[0].props).toMatchObject({
      eyeballOnly: true,
    })
  }
  expect(menuRoutes.find((entry) => entry.name === 'QslEyeballPacking')?.props).toEqual({
    eyeballOnly: true,
  })
})
