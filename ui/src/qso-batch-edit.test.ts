import { readFileSync } from 'node:fs'
import { ModuleKind, transpileModule } from 'typescript'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import type { Qso, QsoPage } from './api'
import * as batch from './qso-batch-edit'
import type { QsoBatchResult } from './qso-batch-edit'
import * as fieldOptions from './qso-field-options'
import * as form from './qso-form'
import * as failures from './request-failure'
import * as query from './qso-query'
import { useScopedRequest } from './use-scoped-request'

const { put, post } = vi.hoisted(() => ({ put: vi.fn(), post: vi.fn() }))
vi.mock('@halo-dev/api-client', () => ({ axiosInstance: { put, post } }))

const bands = [
  { name: '20m', from: '14', to: '14.35' },
  { name: '2m', from: '144', to: '148' },
]
function qso(id = 'first', changes: Partial<Qso> = {}): Qso {
  return {
    ...form.emptyQso('BI1ABC/P'),
    qsoId: id,
    callsignId: 'radio-a',
    activityId: 'activity-a',
    activityName: '已有活动',
    qsoDate: '2026-12-06',
    timeOn: '01:02',
    call: 'BG1ABC',
    mode: 'SSB',
    freq: '14.25',
    band: '20m',
    myCity: '北京',
    qth: '上海',
    details: { submode: 'USB', notes: '原备注\n原频率：旧格式', comment: '原通联说明' },
    deleted: false,
    cardSuppressed: false,
    cardSuppressionPending: false,
    createdBy: 'creator',
    createdAt: '2026-12-06T01:02:03Z',
    updatedBy: 'creator',
    updatedAt: '2026-12-06T01:02:03Z',
    version: 7,
    auditPending: false,
    referencePending: false,
    referenceWarnings: [],
    contactProfileId: 'profile-a',
    importOrigin: null,
    ...changes,
  }
}
function rejected(status?: number) {
  return {
    isAxiosError: true,
    ...(status === undefined ? {} : { response: { status, data: { message: '本条被拒绝' } } }),
  }
}
beforeEach(() => {
  put.mockReset().mockResolvedValue({ data: qso() })
  post.mockReset().mockResolvedValue({ data: qso() })
})

describe('批量覆盖只修改明确指定的字段', () => {
  it('服务端返回原版本时明确显示未变化，仍作为成功记录', async () => {
    const results: QsoBatchResult[] = []
    await batch.runQsoBatch(
      'radio-a',
      [qso()],
      { action: 'overwrite', field: 'mode', value: 'SSB', confirmIncomplete: false },
      () => false,
      (row) => results.push(row),
    )
    expect(results[0]).toMatchObject({
      outcome: 'saved',
      message: '未变化（原内容已是所填值）',
    })
  })

  it('保留模式的原子模式，笔记整段替换但不修改其他 details 或源记录', () => {
    const original = qso()
    expect(batch.qsoOverwriteInput(original, 'mode', 'CW')).toEqual({
      ...form.qsoToForm(original),
      mode: 'CW',
    })
    const input = batch.qsoOverwriteInput(original, 'notes', '新笔记')
    expect(input).toEqual({
      ...form.qsoToForm(original),
      details: { ...original.details, notes: '新笔记' },
    })
    expect(original.details?.notes).toBe('原备注\n原频率：旧格式')
    expect(batch.qsoOverwriteInput(original, 'qth', '新地点')).toEqual({
      ...form.qsoToForm(original),
      qth: '新地点',
    })
  })

  it('频率保留已有波段，空波段仅用目录唯一推导，歧义或范围外不猜测', () => {
    const conflict = batch.qsoOverwriteInput(qso(), 'freq', '145.5', bands)
    expect(conflict.band).toBe('20m')
    expect(conflict.confirmFrequencyConflict).toBe(false)
    expect(batch.qsoOverwriteInput(qso('empty', { band: null }), 'freq', '145.5', bands).band).toBe(
      '2m',
    )
    expect(batch.qsoOverwriteInput(qso('empty', { band: null }), 'freq', '999', bands).band).toBe(
      '',
    )
    const overlap = [...bands, { name: 'overlap', from: '145', to: '146' }]
    expect(
      batch.qsoOverwriteInput(qso('empty', { band: null }), 'freq', '145.5', overlap).band,
    ).toBe('')
  })

  it('使用每条勾选时版本和完整字段，服务端 MODE 冲突拒绝后继续其他记录', async () => {
    put.mockRejectedValueOnce(rejected(400))
    const records = [qso(), qso('second', { version: 19, details: { notes: '另一条' } })]
    const results: QsoBatchResult[] = []
    await batch.runQsoBatch(
      'radio-a',
      records,
      { action: 'overwrite', field: 'mode', value: 'CW', confirmIncomplete: false },
      () => false,
      (row) => results.push(row),
    )
    expect(results.map((row) => row.outcome)).toEqual(['failed', 'saved'])
    expect(put).toHaveBeenNthCalledWith(1, expect.stringContaining('/qsos/first'), {
      ...form.qsoToForm(records[0]),
      mode: 'CW',
      version: 7,
      confirmIncomplete: false,
    })
    expect(put).toHaveBeenNthCalledWith(2, expect.stringContaining('/qsos/second'), {
      ...form.qsoToForm(records[1]),
      mode: 'CW',
      version: 19,
      confirmIncomplete: false,
    })
  })

  it('缺项未确认不提交该条，明确确认后保留未知资料，完整记录不附加缺项确认', async () => {
    const partial = qso('partial', { qsoDate: null, myCity: null })
    const results: QsoBatchResult[] = []
    const command = {
      action: 'overwrite',
      field: 'notes',
      value: '新笔记',
      confirmIncomplete: false,
    } as const
    await batch.runQsoBatch(
      'radio-a',
      [partial, qso()],
      command,
      () => false,
      (row) => results.push(row),
    )
    expect(results[0].message).toContain('尚未确认保留缺项')
    expect(put).toHaveBeenCalledTimes(1)
    await batch.runQsoBatch(
      'radio-a',
      [partial],
      { ...command, confirmIncomplete: true },
      () => false,
      () => {},
    )
    expect(put.mock.lastCall?.[1]).toMatchObject({
      qsoDate: '',
      myCity: '',
      version: 7,
      confirmIncomplete: true,
      details: { notes: '新笔记', submode: 'USB', comment: '原通联说明' },
    })
  })

  it('无勾选或内容为空时不写入，批量操作不能清空字段', async () => {
    const results: QsoBatchResult[] = []
    await batch.runQsoBatch(
      'radio-a',
      [],
      { action: 'delete' },
      () => false,
      (row) => results.push(row),
    )
    await batch.runQsoBatch(
      'radio-a',
      [qso()],
      { action: 'overwrite', field: 'qth', value: '  ', confirmIncomplete: true },
      () => false,
      (row) => results.push(row),
    )
    expect(put).not.toHaveBeenCalled()
    expect(post).not.toHaveBeenCalled()
    expect(results[0].message).toContain('不清空')
  })
})

describe('前台批量操作的部分失败和停止', () => {
  it.each([400, 404, 409])('明确的 %s 失败继续下一条，删除携带各自版本', async (status) => {
    post.mockRejectedValueOnce(rejected(status))
    const results: QsoBatchResult[] = []
    await batch.runQsoBatch(
      'radio-a',
      [qso(), qso('second', { version: 21 })],
      { action: 'delete' },
      () => false,
      (row) => results.push(row),
    )
    expect(results.map((row) => row.outcome)).toEqual(['failed', 'saved'])
    expect(post).toHaveBeenNthCalledWith(2, expect.stringContaining('/second/soft-delete'), {
      version: 21,
    })
  })

  it.each([401, 403, 503, undefined])('权限失败或结果未知 %s 停止，不自动重发', async (status) => {
    post.mockResolvedValueOnce({ data: qso() }).mockRejectedValueOnce(rejected(status))
    const results: QsoBatchResult[] = []
    await batch.runQsoBatch(
      'radio-a',
      [qso(), qso('second'), qso('third')],
      { action: 'delete' },
      () => false,
      (row) => results.push(row),
    )
    expect(post).toHaveBeenCalledTimes(2)
    expect(results.map((row) => row.outcome)).toEqual([
      'saved',
      status === undefined || status >= 500 ? 'unconfirmed' : 'failed',
    ])
  })

  it('取消时等当前写入返回并保留其结果，不再提交下一条', async () => {
    let finish!: (value: { data: Qso }) => void
    post.mockReturnValueOnce(
      new Promise((resolve) => {
        finish = resolve
      }),
    )
    let stopped = false
    const results: QsoBatchResult[] = []
    const running = batch.runQsoBatch(
      'radio-a',
      [qso(), qso('second')],
      { action: 'delete' },
      () => stopped,
      (row) => results.push(row),
    )
    stopped = true
    expect(results).toEqual([])
    finish({ data: qso() })
    await running
    expect(post).toHaveBeenCalledTimes(1)
    expect(results).toHaveLength(1)
    expect(results[0].outcome).toBe('saved')
  })
})

const filename = 'QsoBatchEditDialog.vue'
const source = readFileSync(new URL('./components/' + filename, import.meta.url), 'utf8')
const script = compileScript(parse(source, { filename }).descriptor, { id: filename })
const compiled = transpileModule(script.content, {
  compilerOptions: { module: ModuleKind.CommonJS },
}).outputText
interface Panel {
  mode: vue.Ref<'fill' | 'activity' | 'overwrite' | 'delete'>
  overwriteField: vue.Ref<batch.QsoOverwriteField>
  overwriteValue: vue.Ref<string>
  confirmIncomplete: vue.Ref<boolean>
  canSubmit: vue.ComputedRef<boolean>
  results: vue.Ref<QsoBatchResult[]>
  busy: vue.Ref<boolean>
  finished: vue.Ref<boolean>
  preparationError: vue.Ref<string>
  execute: () => Promise<void>
  submit: () => void
  close: () => void
}
function openPanel(records: Qso[], manage = true) {
  const warning = vi.fn()
  const emit = vi.fn()
  const getOptions = vi.fn().mockResolvedValue({ bands })
  let unmount!: () => void
  const props = vue.reactive({
    records,
    activityFilter: '',
    initialMode: 'fill',
    instance: {
      callsignId: 'radio-a',
      blocked: false,
      permissions: { p02Operate: true, p02Manage: manage },
    },
  })
  const modules: Record<string, unknown> = {
    vue: {
      ...vue,
      onUnmounted: (fn: () => void) => {
        unmount = fn
      },
    },
    '@halo-dev/components': { Dialog: { warning } },
    '../qso-batch-edit': batch,
    '../qso-field-options': { ...fieldOptions, getQsoFieldOptions: getOptions },
    '../qso-form': form,
    '../request-failure': failures,
  }
  const exports = {} as { default: { setup: (props: unknown, context: unknown) => Panel } }
  new Function('require', 'exports', compiled)((name: string) => {
    if (name.endsWith('.vue')) return { default: {} }
    if (!(name in modules)) throw new Error('Unexpected dependency: ' + name)
    return modules[name]
  }, exports)
  const panel = exports.default.setup(props, { expose() {}, emit })
  return { panel, props, emit, warning, getOptions, unmount }
}

describe('批量弹窗的确认与结果保留', () => {
  it('历史缺项必须人工勾选；缺少选择、权限和空内容均不可提交', async () => {
    const { panel, props } = openPanel([qso('partial', { qsoDate: null })])
    panel.mode.value = 'overwrite'
    panel.overwriteField.value = 'notes'
    panel.overwriteValue.value = '新笔记'
    expect(panel.canSubmit.value).toBe(false)
    await panel.execute()
    expect(put).not.toHaveBeenCalled()
    panel.confirmIncomplete.value = true
    expect(panel.canSubmit.value).toBe(true)
    panel.overwriteValue.value = ' '
    expect(panel.canSubmit.value).toBe(false)
    panel.mode.value = 'delete'
    props.instance.permissions.p02Manage = false
    expect(panel.canSubmit.value).toBe(false)
    props.instance.permissions.p02Manage = true
    props.records = []
    expect(panel.canSubmit.value).toBe(false)
  })

  it('删除需确认具体数量和保留规则，确认前不写入', async () => {
    const { panel, warning } = openPanel([qso(), qso('second')])
    panel.mode.value = 'delete'
    panel.submit()
    expect(post).not.toHaveBeenCalled()
    const confirmation = warning.mock.calls[0][0]
    expect(confirmation.title).toContain('2 条')
    expect(confirmation.confirmType).toBe('danger')
    expect(confirmation.description).toContain('不释放库存耗用')
    await confirmation.onConfirm()
    expect(post).toHaveBeenCalledTimes(2)
  })

  it('权限失败保留此前结果和未处理范围，不上抛导致弹窗消失的权限事件', async () => {
    post.mockResolvedValueOnce({ data: qso() }).mockRejectedValueOnce(rejected(403))
    const { panel, emit } = openPanel([qso(), qso('second'), qso('third')])
    panel.mode.value = 'delete'
    await panel.execute()
    expect(panel.results.value.map((row) => row.outcome)).toEqual(['saved', 'failed'])
    expect(panel.finished.value).toBe(true)
    expect(emit.mock.calls).toEqual([['completed', ['first']]])
    expect(post).toHaveBeenCalledTimes(2)
  })

  it('频率目录加载中停止后加载失败不写入；再次明确执行可推导空波段并提交', async () => {
    const { panel, getOptions } = openPanel([qso('empty', { band: null })])
    panel.mode.value = 'overwrite'
    panel.overwriteField.value = 'freq'
    panel.overwriteValue.value = '145.5'
    let rejectOptions!: (error: Error) => void
    getOptions.mockReturnValueOnce(
      new Promise((_, reject) => {
        rejectOptions = reject
      }),
    )
    const preparing = panel.execute()
    panel.close()
    rejectOptions(new Error('目录失败'))
    await preparing
    expect(put).not.toHaveBeenCalled()
    expect(panel.preparationError.value).toContain('未开始修改')
    expect(panel.finished.value).toBe(false)
    await panel.execute()
    expect(put).toHaveBeenCalledTimes(1)
    expect(put.mock.lastCall?.[1]).toMatchObject({ freq: '145.5', band: '2m', version: 7 })
  })

  it.each(['cancel', 'unmount'] as const)('%s 停止后续提交，当前结果仍记录', async (action) => {
    let finish!: (value: { data: Qso }) => void
    post.mockReturnValueOnce(
      new Promise((resolve) => {
        finish = resolve
      }),
    )
    const { panel, unmount, emit } = openPanel([qso(), qso('second')])
    panel.mode.value = 'delete'
    const running = panel.execute()
    if (action === 'cancel') panel.close()
    else unmount()
    expect(panel.busy.value).toBe(true)
    finish({ data: qso() })
    await running
    expect(post).toHaveBeenCalledTimes(1)
    expect(panel.results.value[0].outcome).toBe('saved')
    expect(panel.finished.value).toBe(true)
    expect(emit.mock.calls.some(([name]) => name === 'close')).toBe(false)
  })
})

it('列表保留跨页勾选及其版本，完成后先展示结果，关闭弹窗才刷新', async () => {
  const filename = 'QsoRecords.vue'
  const source = readFileSync(new URL('./views/' + filename, import.meta.url), 'utf8')
  const script = compileScript(parse(source, { filename }).descriptor, { id: filename })
  const code = transpileModule(script.content, {
    compilerOptions: { module: ModuleKind.CommonJS },
  }).outputText
  const first = qso('first', { version: 3 })
  const second = qso('second', { version: 9 })
  const route = vue.reactive({ query: {} as Record<string, unknown> })
  const list = vi.fn().mockResolvedValue({ items: [first], page: 1, size: 20, total: 21 })
  const props = vue.reactive({
    instance: {
      callsignId: 'radio-a',
      blocked: false,
      permissions: { p02Operate: true, p02Manage: true, p03Operate: false },
    },
  })
  const modules: Record<string, unknown> = {
    vue,
    'vue-router': { useRoute: () => route, useRouter: () => ({ push: vi.fn() }) },
    '@halo-dev/components': {},
    '../card-build-api': { canOpenCardBuild: () => false },
    '../use-scoped-request': { useScopedRequest },
    '../qso-query-api': { qsoQueryApi: { list } },
    '../qso-query': query,
  }
  interface RecordsPage {
    data: vue.Ref<QsoPage | undefined>
    selected: Map<string, Qso>
    editTargets: vue.Ref<{ records: Qso[]; initialMode: 'fill' } | undefined>
    selectQso: (id: string, checked: boolean) => void
    acceptBatchResult: (ids: string[]) => void
    closeBatchEdit: () => void
  }
  const exports = {} as { default: { setup: (props: unknown, context: unknown) => RecordsPage } }
  new Function('require', 'exports', code)((name: string) => {
    if (name.endsWith('.vue')) return { default: {} }
    if (!(name in modules)) throw new Error('Unexpected dependency: ' + name)
    return modules[name]
  }, exports)
  const scope = vue.effectScope()
  const page = scope.run(() => exports.default.setup(props, { expose() {}, emit() {} }))!
  try {
    await vue.nextTick()
    page.selectQso('first', true)
    list.mockResolvedValue({ items: [second], page: 2, size: 20, total: 21 })
    route.query = { page: '2' }
    await vue.nextTick()
    await vue.nextTick()
    page.selectQso('second', true)
    expect([...page.selected.values()].map(({ qsoId, version }) => [qsoId, version])).toEqual([
      ['first', 3],
      ['second', 9],
    ])
    page.editTargets.value = { records: [...page.selected.values()], initialMode: 'fill' }
    const callsBeforeResults = list.mock.calls.length
    page.acceptBatchResult(['first'])
    expect([...page.selected.keys()]).toEqual(['second'])
    expect(list).toHaveBeenCalledTimes(callsBeforeResults)
    props.instance.permissions.p02Operate = false
    await vue.nextTick()
    expect(page.editTargets.value?.records).toHaveLength(2)
    page.closeBatchEdit()
    expect(page.editTargets.value).toBeUndefined()
    expect(list).toHaveBeenCalledTimes(callsBeforeResults + 1)
  } finally {
    scope.stop()
  }
})
