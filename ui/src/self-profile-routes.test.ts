import { readFileSync } from 'node:fs'
import { ModuleKind, transpileModule } from 'typescript'
import { expect, it } from 'vitest'

interface Route {
  name: string
  path: string
  meta?: { permissions?: string[] }
  children?: Route[]
}
const source = readFileSync(new URL('./index.ts', import.meta.url), 'utf8')
const script = transpileModule(source, {
  compilerOptions: { module: ModuleKind.CommonJS },
}).outputText
const modules: Record<string, unknown> = {
  '@halo-dev/ui-shared': { definePlugin: (value: unknown) => value },
  '@halo-dev/components': { IconBookRead: {}, IconTeam: {} },
  vue: { markRaw: (value: unknown) => value },
  'vue-router': { RouterView: {} },
  './style.css': {},
}
const exported = {} as {
  default: { ucRoutes: { parentName: string; route: Route }[]; routes: { route: Route }[] }
}
new Function('require', 'exports', script)((name: string) => {
  if (!(name in modules)) throw new Error(`Unexpected eager dependency: ${name}`)
  return modules[name]
}, exported)

it('本人资料和邀请页挂在受Halo登录保护的UC Root，不要求隐藏角色不提供的UI权限', () => {
  expect(
    exported.default.ucRoutes.map((value) => ({
      parent: value.parentName,
      name: value.route.name,
      path: value.route.path,
    })),
  ).toEqual([
    { parent: 'Root', name: 'QslSelfProfiles', path: '/qsl-profile' },
    { parent: 'Root', name: 'QslRegistrationInvitations', path: '/qsl-invitations' },
  ])
  for (const value of exported.default.ucRoutes)
    expect(value.route.meta?.permissions).toBeUndefined()
})

it('移除UC不可获取的权限标记不改变后台公共资料和站点治理门槛', () => {
  const reference = exported.default.routes.find(
    (value) => value.route.name === 'QslReference',
  )!.route
  expect(reference.meta?.permissions).toEqual(['plugin:qsl-management:use'])
  expect(
    reference.children!.find((value) => value.name === 'QslSharedProfilesSection')!.meta
      ?.permissions,
  ).toEqual(['plugin:qsl-management:use'])
  const team = exported.default.routes.find((value) => value.route.name === 'QslTeam')!.route
  expect(team.children!.find((value) => value.name === 'QslBackup')!.meta?.permissions).toEqual([
    'plugin:qsl-management:site-governance',
  ])
})
