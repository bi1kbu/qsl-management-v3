import { effectScope } from 'vue'
import { describe, expect, it, vi } from 'vitest'
import { useReferenceDetail } from './use-reference-detail'

vi.mock('@halo-dev/components', () => ({ Toast: { success: vi.fn() } }))

function responseFailure(status: number) {
  return { isAxiosError: true, response: { status, data: { message: '当前记录已变化' } } }
}

describe('共享资料修改反馈', () => {
  it('版本冲突重新读取实际版本且不清空编辑器所依赖的记录', async () => {
    const scope = effectScope()
    let readCount = 0
    let completeRead!: (value: { version: number }) => void
    const detail = scope.run(() =>
      useReferenceDetail(async () => {
        if (++readCount === 1) return { version: 1 }
        return new Promise<{ version: number }>((resolve) => {
          completeRead = resolve
        })
      }),
    )!
    await detail.load()
    const saving = detail.perform(async () => {
      throw responseFailure(409)
    })
    await Promise.resolve()
    expect(detail.data.value).toEqual({ version: 1 })
    expect(detail.busy.value).toBe(true)
    completeRead({ version: 2 })
    expect(await saving).toBe(false)
    expect(detail.data.value).toEqual({ version: 2 })
    expect(detail.error.value).toContain('输入仍保留')
    scope.stop()
  })

  it('权限撤销清除受限详情，不保留旧资料可见', async () => {
    const scope = effectScope()
    const detail = scope.run(() => useReferenceDetail(async () => ({ subject: '受限档案' })))!
    await detail.load()
    expect(
      await detail.perform(async () => {
        throw responseFailure(403)
      }),
    ).toBe(false)
    expect(detail.data.value).toBeUndefined()
    expect(detail.failure.value?.forbidden).toBe(true)
    scope.stop()
  })

  it('保存结果不明时保留已读记录并明确要求核对，不假报成功或自动重试', async () => {
    const scope = effectScope()
    const detail = scope.run(() => useReferenceDetail(async () => ({ version: 1 })))!
    await detail.load()
    let writes = 0
    expect(
      await detail.perform(async () => {
        writes++
        throw new Error('连接中断')
      }),
    ).toBe(false)
    expect(writes).toBe(1)
    expect(detail.data.value).toEqual({ version: 1 })
    expect(detail.error.value).toContain('保存结果尚未确认')
    scope.stop()
  })
})
