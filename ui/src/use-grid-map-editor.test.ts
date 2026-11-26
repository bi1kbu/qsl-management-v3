import { effectScope } from 'vue'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { gridMapSettingsApi, type GridMapSettings } from './grid-map-api'
import { useGridMapEditor } from './use-grid-map-editor'

vi.mock('./grid-map-api', () => ({
  gridMapSettingsApi: { get: vi.fn(), save: vi.fn(), retry: vi.fn() },
}))
const saved: GridMapSettings = { version: 8, value: true, canManage: true, auditPending: false }

describe('地图设置编辑', () => {
  beforeEach(() => {
    vi.resetAllMocks()
  })

  it('未知写入保留选择，阻止重放，重新读取后采用真实设置与版本', async () => {
    const scope = effectScope()
    const editor = scope.run(() => useGridMapEditor('instance-a'))!
    vi.mocked(gridMapSettingsApi.get).mockResolvedValue(saved)
    await editor.read()
    editor.draft.value = false
    vi.mocked(gridMapSettingsApi.save).mockRejectedValue(new Error('连接中断'))
    expect(await editor.write()).toBe(false)
    expect(editor.draft.value).toBe(false)
    expect(editor.dirty.value).toBe(true)
    expect(editor.attemptedWrite.value).toBe(true)
    expect(editor.needsReload.value).toBe(true)
    expect(await editor.write()).toBe(false)
    expect(gridMapSettingsApi.save).toHaveBeenCalledTimes(1)
    vi.mocked(gridMapSettingsApi.get).mockResolvedValue({ ...saved, version: 10, value: false })
    await editor.read()
    expect(editor.dirty.value).toBe(false)
    expect(editor.needsReload.value).toBe(false)
    editor.draft.value = true
    vi.mocked(gridMapSettingsApi.save).mockResolvedValue({ ...saved, version: 12 })
    expect(await editor.write()).toBe(true)
    expect(gridMapSettingsApi.save).toHaveBeenLastCalledWith('instance-a', 10, true)
    expect(editor.request.data.value?.version).toBe(12)
    scope.stop()
  })

  it('只读与审计待补状态不能保存，补记使用独立动作', async () => {
    const scope = effectScope()
    const editor = scope.run(() => useGridMapEditor(null))!
    vi.mocked(gridMapSettingsApi.get).mockResolvedValue({ ...saved, canManage: false })
    await editor.read()
    editor.draft.value = false
    expect(await editor.write()).toBe(false)
    expect(editor.attemptedWrite.value).toBe(false)
    vi.mocked(gridMapSettingsApi.get).mockResolvedValue({ ...saved, auditPending: true })
    await editor.read()
    editor.draft.value = false
    expect(await editor.write()).toBe(false)
    vi.mocked(gridMapSettingsApi.retry).mockResolvedValue({ ...saved, version: 9 })
    expect(await editor.write(true)).toBe(true)
    expect(gridMapSettingsApi.retry).toHaveBeenCalledWith(null)
    expect(gridMapSettingsApi.save).not.toHaveBeenCalled()
    scope.stop()
  })

  it('权限失效清空设置，不能继续保存', async () => {
    const scope = effectScope()
    const editor = scope.run(() => useGridMapEditor('instance-a'))!
    vi.mocked(gridMapSettingsApi.get).mockResolvedValue(saved)
    await editor.read()
    editor.draft.value = false
    vi.mocked(gridMapSettingsApi.save).mockRejectedValue({
      isAxiosError: true,
      response: { status: 403 },
    })
    expect(await editor.write()).toBe(false)
    expect(editor.request.data.value).toBeUndefined()
    expect(editor.request.failure.value?.forbidden).toBe(true)
    expect(editor.dirty.value).toBe(false)
    scope.stop()
  })

  it('离开编辑器后迟到的保存结果不能触发成功或回填', async () => {
    const scope = effectScope()
    const editor = scope.run(() => useGridMapEditor('instance-a'))!
    vi.mocked(gridMapSettingsApi.get).mockResolvedValue(saved)
    await editor.read()
    editor.draft.value = false
    let finish!: (value: GridMapSettings) => void
    vi.mocked(gridMapSettingsApi.save).mockReturnValue(
      new Promise((resolve) => {
        finish = resolve
      }),
    )
    const result = editor.write()
    scope.stop()
    finish({ ...saved, value: false, version: 10 })
    expect(await result).toBe(false)
    expect(editor.request.data.value).toBeUndefined()
  })
})
