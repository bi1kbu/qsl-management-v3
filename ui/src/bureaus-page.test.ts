import { readFileSync } from 'node:fs'
import { ModuleKind, transpileModule } from 'typescript'
import { expect, it, vi } from 'vitest'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import { useScopedRequest } from './use-scoped-request'

it('启用状态依次切换为启用、停用和全部，并保留其他筛选条件', async () => {
  const filename = 'Bureaus.vue'
  const source = readFileSync(new URL(`./views/${filename}`, import.meta.url), 'utf8')
  const script = compileScript(parse(source, { filename }).descriptor, { id: filename })
  const compiled = transpileModule(script.content, {
    compilerOptions: { module: ModuleKind.CommonJS },
  }).outputText
  const list = vi.fn().mockResolvedValue({ items: [], page: 1, size: 20, total: 0 })
  const dependencies: Record<string, unknown> = {
    vue,
    '@halo-dev/components': {},
    '../bureau-api': { bureauApi: { list } },
    '../use-scoped-request': { useScopedRequest },
  }
  const exports = {} as {
    default: {
      setup: (
        props: object,
        context: object,
      ) => {
        cycleEnabledFilter(): void
        search(): void
        query: vue.Ref<string>
        deleted: vue.Ref<boolean>
        page: vue.Ref<number>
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

  try {
    expect(list).toHaveBeenLastCalledWith({
      query: '',
      enabled: undefined,
      deleted: false,
      page: 1,
      size: 20,
    })
    view.query.value = '华北'
    view.deleted.value = true
    view.search()
    view.page.value = 3
    await vue.nextTick()

    for (const enabled of [true, false, undefined]) {
      view.cycleEnabledFilter()
      await vue.nextTick()
      expect(list).toHaveBeenLastCalledWith({
        query: '华北',
        enabled,
        deleted: true,
        page: 1,
        size: 20,
      })
    }
  } finally {
    scope.stop()
  }
})
