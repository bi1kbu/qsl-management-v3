import { effectScope } from 'vue'
import { describe, expect, it } from 'vitest'
import { useScopedRequest } from './use-scoped-request'

describe('实例作用域读取', () => {
  it('切换立即清除旧内容，晚返回的旧实例不能覆盖当前结果', async () => {
    const scope = effectScope()
    const request = scope.run(() => useScopedRequest<string[]>())!
    await request.run(async () => ['旧实例已显示记录'])
    let finishOld!: (value: string[]) => void
    const oldRead = request.run(
      () =>
        new Promise<string[]>((resolve) => {
          finishOld = resolve
        }),
    )
    expect(request.data.value).toBeUndefined()
    expect(await request.run(async () => ['新实例记录'])).toEqual(['新实例记录'])
    finishOld(['旧实例慢记录'])
    expect(await oldRead).toBeUndefined()
    expect(request.data.value).toEqual(['新实例记录'])
    scope.stop()
  })

  it('旧实例请求失败不能覆盖新实例成功；离页后不能回填', async () => {
    const scope = effectScope()
    const request = scope.run(() => useScopedRequest<string>())!
    let rejectOld!: (reason: Error) => void
    const oldRead = request.run(
      () =>
        new Promise<string>((_, reject) => {
          rejectOld = reject
        }),
    )
    await request.run(async () => '新实例')
    rejectOld(new Error('旧实例失败'))
    await oldRead
    expect(request.failure.value).toBeUndefined()
    let finish!: (value: string) => void
    const reading = request.run(
      () =>
        new Promise<string>((resolve) => {
          finish = resolve
        }),
    )
    scope.stop()
    finish('已离开的实例')
    expect(await reading).toBeUndefined()
    expect(request.data.value).toBeUndefined()
    expect(request.loading.value).toBe(false)
  })

  it('真实失败保留错误且不返回伪造空列表', async () => {
    const scope = effectScope()
    const request = scope.run(() => useScopedRequest<string[]>())!
    await request.run(async () => {
      throw new Error('存储不可用')
    })
    expect(request.data.value).toBeUndefined()
    expect(request.failure.value?.message).toBe('存储不可用')
    expect(request.loading.value).toBe(false)
    scope.stop()
  })
})
