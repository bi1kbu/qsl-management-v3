import { readFileSync } from 'node:fs'
import { ModuleKind, transpileModule } from 'typescript'
import { expect, it } from 'vitest'
import { createMemoryHistory, createRouter, type RouteRecordRaw } from 'vue-router'

interface Route {
  name: string
  path: string
  meta?: { permissions?: string[]; menu?: { name: string; group?: string } }
  children?: Route[]
}
const source = readFileSync(new URL('./index.ts', import.meta.url), 'utf8')
const script = transpileModule(source, {
  compilerOptions: { module: ModuleKind.CommonJS },
}).outputText
const modules: Record<string, unknown> = {
  '@halo-dev/ui-shared': { definePlugin: (value: unknown) => value },
  '@halo-dev/components': { IconBookRead: {}, IconSettings: {}, IconTeam: {} },
  vue: { markRaw: (value: unknown) => value },
  'vue-router': { RouterView: {} },
  './style.css': {},
}
const exported = {} as {
  default: {
    ucRoutes: { parentName: string; route: Route }[]
    routes: { parentName: string; route: Route }[]
  }
}
new Function('require', 'exports', script)((name: string) => {
  if (!(name in modules)) throw new Error(`Unexpected eager dependency: ${name}`)
  return modules[name]
}, exported)

it('本人资料、邀请和手册挂在受Halo登录保护的UC Root，无需QSL后台权限', () => {
  expect(
    exported.default.ucRoutes.map((value) => ({
      parent: value.parentName,
      name: value.route.name,
      path: value.route.path,
    })),
  ).toEqual([
    { parent: 'Root', name: 'QslSelfProfiles', path: '/qsl-profile' },
    { parent: 'Root', name: 'QslRegistrationInvitations', path: '/qsl-invitations' },
    { parent: 'Root', name: 'QslUcManual', path: '/qsl-manual' },
  ])
  for (const value of exported.default.ucRoutes)
    expect(value.route.meta?.permissions).toBeUndefined()
  const selfProfile = exported.default.ucRoutes.find(({ route }) => route.path === '/qsl-profile')
  expect(selfProfile?.route.meta?.menu).toMatchObject({
    name: '我的呼号',
    group: '业余无线电管理系统',
  })
})

it.each([
  ['/qsl-invitations', '邀请注册'],
  ['/qsl-manual', '使用手册'],
])('%s 在控制台和用户中心均挂靠业余无线电管理系统分组', (path, name) => {
  for (const routes of [exported.default.routes, exported.default.ucRoutes]) {
    const entry = routes.find(({ route }) => route.path === path)
    expect(entry?.parentName).toBe('Root')
    expect(entry?.route.meta?.menu).toMatchObject({ name, group: '业余无线电管理系统' })
    expect(entry?.route.meta?.permissions).toBeUndefined()
  }
})

it('移除UC不可获取的权限标记不改变后台公共资料和站点治理门槛', () => {
  const reference = exported.default.routes.find(
    (value) => value.route.name === 'QslReference',
  )!.route
  expect(reference.meta?.permissions).toEqual(['plugin:qsl-management-v3:use'])
  expect(
    reference.children!.find((value) => value.name === 'QslSharedProfilesSection')!.meta
      ?.permissions,
  ).toEqual(['plugin:qsl-management-v3:use'])
  const settings = exported.default.routes.find(
    (value) => value.route.name === 'QslSystemSettings',
  )!.route
  expect(settings.children!.find((value) => value.name === 'QslBackup')!.meta?.permissions).toEqual(
    ['plugin:qsl-management-v3:site-governance'],
  )
})

it('控制台的呼号管理归入业余无线电管理系统，展示卡片申请设置', () => {
  const entry = exported.default.routes.find(({ route }) => route.path === '/qsl-callsign')
  expect(entry?.parentName).toBe('Root')
  expect(entry?.route.meta).toMatchObject({
    permissions: ['plugin:qsl-management-v3:use'],
    menu: { name: '呼号管理', group: '业余无线电管理系统' },
  })
  expect(entry?.route.children?.filter(({ meta }) => meta?.menu).map(({ path }) => path)).toEqual([
    'grants',
    'profile',
    'applications',
  ])
  expect(
    entry?.route.children?.find(({ name }) => name === 'QslApplicationSettings')?.meta,
  ).toMatchObject({
    title: '卡片申请设置',
    menu: { name: '卡片申请设置' },
  })
})

it('认领审核是团队管理的全站子菜单，旧链接保留并继续使用审核权限', async () => {
  const team = exported.default.routes.find(({ route }) => route.name === 'QslTeam')!.route
  const callsign = exported.default.routes.find(({ route }) => route.name === 'QslCallsign')!.route
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [team as RouteRecordRaw, callsign as RouteRecordRaw],
  })
  const route = router.resolve({ name: 'QslProfileClaimReviews' })
  expect(route.fullPath).toBe('/qsl-team/claim-reviews')
  expect(route.meta).toMatchObject({
    qslInstance: false,
    permissions: ['plugin:qsl-management-v3:claim-review'],
    menu: { name: '呼号认领审核' },
  })
  expect(router.resolve({ name: 'QslCallsignProfile' }).meta.qslInstance).toBe('station')
  const redirects: string[] = []
  router.beforeEach((to) => {
    redirects.push(to.fullPath)
    return false
  })
  await router.push('/qsl-callsign/claim-reviews?from=manual#review')
  expect(redirects).toEqual(['/qsl-team/claim-reviews?from=manual#review'])

  const roles = readFileSync(
    new URL('../../src/main/resources/extensions/qsl-roles.yaml', import.meta.url),
    'utf8',
  )
  const rolesWithReview = roles
    .split(/^---$/m)
    .filter((role) => role.includes('plugin:qsl-management-v3:claim-review'))
  expect(rolesWithReview).toHaveLength(1)
  expect(rolesWithReview[0]).toContain('name: qsl-management-callsign-admin')
})
