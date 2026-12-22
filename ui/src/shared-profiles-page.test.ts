import { readFileSync } from 'node:fs'
import { ModuleKind, transpileModule } from 'typescript'
import { expect, it, vi } from 'vitest'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import { renderToString } from 'vue/server-renderer'

it('档案列表显示档案联系邮箱，只把有效的完整地址组标为通信地址正常', async () => {
  const filename = 'SharedProfiles.vue'
  const source = readFileSync(new URL(`./views/${filename}`, import.meta.url), 'utf8')
  const script = compileScript(parse(source, { filename }).descriptor, {
    id: filename,
    inlineTemplate: true,
  })
  const compiled = transpileModule(script.content, {
    compilerOptions: { module: ModuleKind.CommonJS },
  }).outputText
  const address = {
    recipient: '测试收件人',
    addressLine1: '某行政区',
    addressLine2: '测试地址',
    deleted: false,
  }
  const items = [
    { id: 'one', subject: 'BI1ABC', email: 'ham@example.test', addresses: [address] },
    { id: 'two', subject: 'BI1DEF', email: null, addresses: [{ ...address, deleted: true }] },
    { id: 'three', subject: 'BI1GHI', email: '   ', addresses: [{ ...address, recipient: null }] },
  ]
  const section = vue.defineComponent({
    setup:
      (_props, { slots }) =>
      () =>
        vue.h('section', [...(slots.header?.() ?? []), ...(slots.default?.() ?? [])]),
  })
  const exports = {} as { default: vue.Component }
  const profileContactFollowUps = vi.fn().mockResolvedValue({ total: 7 })
  const dependencies: Record<string, unknown> = {
    vue,
    '@halo-dev/components': { VCard: section, VButton: section, VPageHeader: section },
    'vue-router': { useRoute: () => ({ query: {} }), useRouter: () => ({}) },
    '../reference-api': {
      referenceApi: { profiles: () => ({ items, size: 20, total: 3 }), profileContactFollowUps },
    },
    '../request-failure': {},
    '../submission': { createSubmission: () => ({}) },
    '../use-unsaved-form': { useUnsavedForm() {} },
    '../use-scoped-request': {
      useScopedRequest: () => {
        const data = vue.shallowRef()
        return {
          data,
          loading: vue.ref(false),
          failure: vue.shallowRef(),
          run: (load: () => unknown) => {
            const result = load()
            if (result instanceof Promise) {
              vue.onServerPrefetch(async () => (data.value = await result))
            } else data.value = result
          },
        }
      },
    },
  }
  new Function('require', 'exports', compiled)((name: string) => {
    if (name in dependencies) return dependencies[name]
    if (name.endsWith('.vue')) return { default: section }
    throw new Error(`Unexpected render dependency ${name}`)
  }, exports)

  const html = await renderToString(vue.createSSRApp(exports.default))
  expect(profileContactFollowUps).toHaveBeenCalledWith({
    query: '',
    status: 'MISSING_PROFILE',
    page: 1,
    size: 1,
  })
  const toolbar = html.match(/<form class="qsl-list-toolbar">(.*?)<\/form>/)?.[1]
  expect(toolbar).toMatch(/已删除.*呼号搜索/)
  expect(html).toContain('还有共 7 个呼号未建立呼号档案')
  const rows = [...html.matchAll(/<tr>(.*?)<\/tr>/g)].map((match) => match[1])
  const withAddress = rows.find((row) => row.includes('BI1ABC'))
  expect(withAddress).toContain('ham@example.test')
  expect(withAddress).toContain('通信地址正常')
  for (const subject of ['BI1DEF', 'BI1GHI']) {
    const withoutAddress = rows.find((row) => row.includes(subject))
    expect(withoutAddress).toContain('缺少电子邮箱')
    expect(withoutAddress).toContain('缺少通信地址')
  }
  expect(html).not.toContain(address.addressLine1)
  expect(html).not.toContain(address.addressLine2)
})
