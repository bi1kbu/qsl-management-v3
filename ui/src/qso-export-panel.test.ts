import { readFileSync } from 'node:fs'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import { ModuleKind, transpileModule } from 'typescript'
import { expect, it, vi } from 'vitest'
import type { ExportPreview, ExportScope } from './export-api'
import { qsoFiltersFromQuery } from './qso-query'
import { saveFile } from './save-download'

const filename = 'QsoExportPanel.vue'
const source = readFileSync(new URL(`./components/${filename}`, import.meta.url), 'utf8')
const script = compileScript(parse(source, { filename }).descriptor, { id: filename })
const compiled = transpileModule(script.content, {
  compilerOptions: { module: ModuleKind.CommonJS },
}).outputText

interface Panel {
  scope: vue.Ref<ExportScope | 'ACTIVITY'>
  activityId: vue.Ref<string>
  preview: vue.Ref<ExportPreview | null>
  canDownload: vue.ComputedRef<boolean>
  loadPreview(): Promise<void>
}

it.each([false, true])('独立按活动导出覆盖所有页，并保留通联的删除范围 %s', async (deleted) => {
  const filters = {
    from: '2026-11-01',
    to: '2026-11-27',
    activityId: 'list-activity',
    band: '20M',
    mode: 'SSB',
    call: 'BB2BB',
    keyword: 'ignored',
    deleted,
  }
  const exportApi = {
    preview: vi.fn().mockResolvedValue({
      format: 'ADI',
      versions: [{ qsoId: 'activity-log', version: 1 }],
      rows: [{ qsoId: 'activity-log', fields: [] }],
      issues: [],
      canDownload: true,
    }),
  }
  const modules: Record<string, unknown> = {
    vue: { ...vue, onUnmounted: () => {} },
    '@halo-dev/components': {},
    '../api': {},
    '../export-api': { exportApi },
    '../qso-query': { qsoFiltersFromQuery },
    '../save-download': { saveFile },
    '../table-order': {},
  }
  const exports = {} as { default: { setup: (props: unknown, context: unknown) => Panel } }
  new Function('require', 'exports', compiled)((name: string) => {
    if (name.endsWith('.vue')) return { default: {} }
    if (!(name in modules)) throw new Error(`Unexpected export dependency: ${name}`)
    return modules[name]
  }, exports)
  const scope = vue.effectScope()
  try {
    const props = {
      instance: { callsignId: 'radio-a' },
      filters,
      selectedIds: ['picked-log'],
      total: 0,
    }
    const panel = scope.run(() => exports.default.setup(props, { emit: vi.fn(), expose: vi.fn() }))!
    panel.scope.value = 'ACTIVITY'
    await panel.loadPreview()
    expect(exportApi.preview).not.toHaveBeenCalled()
    panel.activityId.value = 'exported-activity'
    await vue.nextTick()
    await panel.loadPreview()
    expect(exportApi.preview).toHaveBeenLastCalledWith('radio-a', {
      scope: 'FILTERED',
      filters: {
        from: '',
        to: '',
        activityId: 'exported-activity',
        band: '',
        mode: '',
        call: '',
        keyword: '',
        deleted,
      },
      qsoIds: [],
      format: 'ADI',
      corrections: [],
      versions: [],
      acknowledgeOmissions: false,
    })
    expect(panel.canDownload.value).toBe(true)

    panel.activityId.value = 'next-activity'
    await vue.nextTick()
    expect(panel.preview.value).toBeNull()
    expect(panel.canDownload.value).toBe(false)

    panel.scope.value = 'SELECTED'
    await vue.nextTick()
    await panel.loadPreview()
    expect(exportApi.preview).toHaveBeenLastCalledWith(
      'radio-a',
      expect.objectContaining({ scope: 'SELECTED', qsoIds: ['picked-log'], filters }),
    )
  } finally {
    scope.stop()
  }
})
