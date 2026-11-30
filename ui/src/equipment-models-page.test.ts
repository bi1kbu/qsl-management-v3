import { readFileSync } from 'node:fs'
import { ModuleKind, transpileModule } from 'typescript'
import { expect, it, vi } from 'vitest'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import { createMemoryHistory, createRouter, type LocationQueryRaw } from 'vue-router'
import { useScopedRequest } from './use-scoped-request'

it('设备资料默认查询全部类型，循环切换类型时保留其他筛选并返回第一页', async () => {
  const filename = 'EquipmentModels.vue'
  const source = readFileSync(new URL(`./views/${filename}`, import.meta.url), 'utf8')
  const script = compileScript(parse(source, { filename }).descriptor, { id: filename })
  const compiled = transpileModule(script.content, {
    compilerOptions: { module: ModuleKind.CommonJS },
  }).outputText
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [{ path: '/equipment', component: {} }],
  })
  await router.push('/equipment?brand=Icom&page=3')
  const equipment = vi.fn().mockResolvedValue({ items: [], page: 1, size: 20, total: 0 })
  const dependencies: Record<string, unknown> = {
    vue,
    '@halo-dev/components': {},
    'vue-router': {
      useRoute: () => ({
        get query() {
          return router.currentRoute.value.query
        },
      }),
      useRouter: () => router,
    },
    '../reference-api': { referenceApi: { equipment } },
    '../request-failure': {},
    '../submission': { createSubmission: () => ({ reset() {} }) },
    '../use-scoped-request': { useScopedRequest },
    '../use-unsaved-form': { useUnsavedForm() {} },
  }
  const exports = {} as {
    default: {
      setup: (
        props: object,
        context: object,
      ) => {
        cycleCategory: () => void
        filter: (changes: LocationQueryRaw) => void
        listQuery: vue.ComputedRef<LocationQueryRaw>
      }
    }
  }
  new Function('require', 'exports', compiled)((name: string) => {
    if (name.endsWith('.vue')) return { default: {} }
    if (!(name in dependencies)) throw new Error(`Unexpected dependency ${name}`)
    return dependencies[name]
  }, exports)
  const scope = vue.effectScope()
  const view = scope.run(() => exports.default.setup({}, { expose() {} }))!

  async function navigate(action: () => void) {
    await new Promise<void>((resolve) => {
      const remove = router.afterEach(() => {
        remove()
        resolve()
      })
      action()
    })
    await vue.nextTick()
  }

  try {
    expect(equipment).toHaveBeenLastCalledWith({
      category: undefined,
      brand: 'Icom',
      page: 3,
      size: 20,
      query: '',
      deleted: false,
    })
    await navigate(view.cycleCategory)
    expect(equipment).toHaveBeenLastCalledWith({
      category: 'RIG',
      brand: 'Icom',
      page: 1,
      size: 20,
      query: '',
      deleted: false,
    })
    await navigate(() => view.filter({ brand: '', q: 'GP', deleted: 'true' }))
    await navigate(() => view.filter({ page: 2 }))
    await navigate(view.cycleCategory)
    expect(equipment).toHaveBeenLastCalledWith({
      category: 'ANTENNA',
      brand: '',
      page: 1,
      size: 20,
      query: 'GP',
      deleted: true,
    })
    expect(view.listQuery.value).toMatchObject({
      category: 'ANTENNA',
      brand: '',
      q: 'GP',
      deleted: 'true',
    })
    await navigate(view.cycleCategory)
    expect(equipment).toHaveBeenLastCalledWith({
      category: undefined,
      brand: '',
      page: 1,
      size: 20,
      query: 'GP',
      deleted: true,
    })
  } finally {
    scope.stop()
  }
})
