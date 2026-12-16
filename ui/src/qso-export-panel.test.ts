import { readFileSync } from 'node:fs'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import { ModuleKind, transpileModule } from 'typescript'
import { expect, it, vi } from 'vitest'
import type { ExportCorrection, ExportFormat, ExportPreview, ExportScope } from './export-api'
import { qsoFiltersFromQuery, type QsoFilters } from './qso-query'

const filename = 'QsoExportPanel.vue'
const source = readFileSync(new URL(`./components/${filename}`, import.meta.url), 'utf8')
const script = compileScript(parse(source, { filename }).descriptor, { id: filename })
const compiled = transpileModule(script.content, {
  compilerOptions: { module: ModuleKind.CommonJS },
}).outputText

interface Panel {
  format: vue.Ref<ExportFormat>
  corrections: vue.Ref<ExportCorrection[]>
  acknowledgeOmissions: vue.Ref<boolean>
  editField(qsoId: string, fieldName: string, value: unknown): void
  scope: vue.Ref<ExportScope | 'ACTIVITY' | 'TAG'>
  activityId: vue.Ref<string>
  tag: vue.Ref<string>
  preview: vue.Ref<ExportPreview | null>
  canDownload: vue.ComputedRef<boolean>
  loadPreview(): Promise<void>
  download(): Promise<void>
}

function mountPanel(filters: QsoFilters) {
  const exportApi = {
    preview: vi.fn().mockResolvedValue({
      format: 'ADI',
      versions: [{ qsoId: 'activity-log', version: 1 }],
      rows: [{ qsoId: 'activity-log', fields: [] }],
      issues: [],
      canDownload: true,
    }),
    download: vi.fn().mockResolvedValue({ blob: new Blob(), filename: 'qso.adi' }),
  }
  const saveFile = vi.fn()
  const modules: Record<string, unknown> = {
    vue: { ...vue, onUnmounted: () => {} },
    '@halo-dev/components': { Toast: { success: vi.fn() } },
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
  const props = {
    instance: { callsignId: 'radio-a' },
    filters,
    selectedIds: ['picked-log'],
    total: 0,
  }
  const panel = scope.run(() => exports.default.setup(props, { emit: vi.fn(), expose: vi.fn() }))!
  return { panel, exportApi, saveFile, dispose: () => scope.stop() }
}

function listFilters(deleted: boolean): QsoFilters {
  return {
    from: '2026-11-01',
    to: '2026-11-27',
    activityId: 'list-activity',
    band: '20M',
    mode: 'SSB',
    call: 'BB2BB',
    keyword: 'ignored',
    tag: ' 列表标签 ',
    deleted,
  }
}

it.each([false, true])('独立按活动导出覆盖所有页，并保留通联的删除范围 %s', async (deleted) => {
  const filters = listFilters(deleted)
  const { panel, exportApi, dispose } = mountPanel(filters)
  try {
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
        tag: '',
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
    dispose()
  }
})

it.each([false, true])('独立按标签预览和下载同一跨页范围 %s', async (deleted) => {
  const { panel, exportApi, saveFile, dispose } = mountPanel(listFilters(deleted))
  try {
    panel.scope.value = 'TAG'
    expect(panel.tag.value).toBe('列表标签')
    panel.tag.value = '   '
    await panel.loadPreview()
    expect(exportApi.preview).not.toHaveBeenCalled()

    panel.tag.value = ' 会员 '
    await vue.nextTick()
    await panel.loadPreview()
    const request = {
      scope: 'FILTERED',
      filters: { ...qsoFiltersFromQuery({}), deleted, tag: '会员' },
      qsoIds: [],
      format: 'ADI',
      corrections: [],
      versions: [],
      acknowledgeOmissions: false,
    }
    expect(exportApi.preview).toHaveBeenLastCalledWith('radio-a', request)
    await panel.download()
    expect(exportApi.download).toHaveBeenLastCalledWith('radio-a', {
      ...request,
      versions: [{ qsoId: 'activity-log', version: 1 }],
    })
    expect(saveFile).toHaveBeenCalledWith(expect.any(Blob), 'qso.adi')

    panel.tag.value = '台网'
    await vue.nextTick()
    expect(panel.preview.value).toBeNull()
    expect(panel.canDownload.value).toBe(false)
    await panel.download()
    expect(exportApi.download).toHaveBeenCalledTimes(1)
  } finally {
    dispose()
  }
})

it('Cabrillo 本次补正须重新预览和确认遗漏，切换布局后清空旧结果', async () => {
  const { panel, exportApi, saveFile, dispose } = mountPanel(listFilters(false))
  const initial: ExportPreview = {
    format: 'CABRILLO_RST',
    versions: [{ qsoId: 'picked-log', version: 3 }],
    rows: [
      {
        qsoId: 'picked-log',
        call: 'W1AW',
        qsoDate: '2026-12-07',
        fields: [{ name: 'STX_STRING', original: null, value: null, editable: true }],
      },
    ],
    issues: [
      {
        qsoId: 'picked-log',
        fieldName: 'STX_STRING',
        code: 'REQUIRED',
        message: '请补充发送交换内容',
        blocking: true,
        omitted: false,
      },
    ],
    canDownload: false,
  }
  try {
    panel.format.value = 'CABRILLO_RST'
    await vue.nextTick()
    exportApi.preview.mockResolvedValueOnce(initial)
    await panel.loadPreview()
    expect(panel.canDownload.value).toBe(false)
    panel.editField('picked-log', 'STX_STRING', '001')
    await panel.download()
    expect(exportApi.download).not.toHaveBeenCalled()

    exportApi.preview.mockResolvedValueOnce({
      ...initial,
      issues: [
        {
          qsoId: 'picked-log',
          fieldName: 'TIME_ON',
          code: 'PRECISION',
          message: 'Cabrillo 仅保留分钟',
          blocking: false,
          omitted: true,
        },
      ],
      canDownload: true,
    })
    await panel.loadPreview()
    expect(exportApi.preview).toHaveBeenLastCalledWith(
      'radio-a',
      expect.objectContaining({
        format: 'CABRILLO_RST',
        corrections: [{ qsoId: 'picked-log', fieldName: 'STX_STRING', value: '001' }],
      }),
    )
    expect(panel.canDownload.value).toBe(false)
    panel.acknowledgeOmissions.value = true
    exportApi.download.mockResolvedValueOnce({ blob: new Blob(), filename: 'contest.log' })
    await panel.download()
    expect(exportApi.download).toHaveBeenLastCalledWith(
      'radio-a',
      expect.objectContaining({
        format: 'CABRILLO_RST',
        versions: initial.versions,
        acknowledgeOmissions: true,
      }),
    )
    expect(saveFile).toHaveBeenCalledWith(expect.any(Blob), 'contest.log')

    panel.format.value = 'CABRILLO_GRID'
    await vue.nextTick()
    expect(panel.preview.value).toBeNull()
    expect(panel.corrections.value).toEqual([])
    expect(panel.acknowledgeOmissions.value).toBe(false)
    expect(panel.canDownload.value).toBe(false)
    await panel.loadPreview()
    expect(exportApi.preview).toHaveBeenLastCalledWith(
      'radio-a',
      expect.objectContaining({
        format: 'CABRILLO_GRID',
        corrections: [],
        versions: [],
        acknowledgeOmissions: false,
      }),
    )
  } finally {
    dispose()
  }
})
