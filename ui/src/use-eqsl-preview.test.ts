import { effectScope, type EffectScope } from 'vue'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { useEqslPreview } from './use-eqsl-preview'

const scopes: EffectScope[] = []
const png = () => new Blob(['synthetic PNG response'], { type: 'image/png' })
const settle = async () => {
  await Promise.resolve()
  await Promise.resolve()
}
function openPreview() {
  const scope = effectScope()
  scopes.push(scope)
  return { preview: scope.run(useEqslPreview)!, scope }
}

beforeEach(() => {
  vi.useFakeTimers()
  let count = 0
  vi.spyOn(URL, 'createObjectURL').mockImplementation(() => `blob:preview-${++count}`)
  vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => {})
})
afterEach(() => {
  scopes.splice(0).forEach((scope) => scope.stop())
  vi.restoreAllMocks()
  vi.useRealTimers()
})

describe('实际通联 PNG 预览状态', () => {
  it('连续修改只请求最后一个布局，保留明确过期的上次图片直到新图就绪', async () => {
    const { preview } = openPreview()
    preview.schedule(async () => png(), 0)
    vi.advanceTimersByTime(0)
    await settle()
    expect(preview.url.value).toBe('blob:preview-1')
    const obsolete = vi.fn(async () => png())
    const current = vi.fn(async () => png())
    preview.schedule(obsolete)
    expect(preview.url.value).toBe('blob:preview-1')
    expect(preview.stale.value).toBe(true)
    expect(preview.loading.value).toBe(false)
    expect(URL.revokeObjectURL).not.toHaveBeenCalled()
    vi.advanceTimersByTime(200)
    preview.schedule(current)
    vi.advanceTimersByTime(300)
    await settle()
    expect(obsolete).not.toHaveBeenCalled()
    expect(current).toHaveBeenCalledOnce()
    expect(preview.url.value).toBe('blob:preview-2')
    expect(preview.stale.value).toBe(false)
    expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:preview-1')
  })

  it('取消在途请求，旧请求即使成功也不能覆盖新布局或创建多余URL', async () => {
    const { preview } = openPreview()
    let finishOld!: (blob: Blob) => void
    let oldSignal: AbortSignal | undefined
    preview.schedule((signal) => {
      oldSignal = signal
      return new Promise((resolve) => {
        finishOld = resolve
      })
    }, 0)
    vi.advanceTimersByTime(0)
    preview.schedule(async () => png(), 0)
    expect(oldSignal?.aborted).toBe(true)
    vi.advanceTimersByTime(0)
    await settle()
    finishOld(png())
    await settle()
    expect(preview.url.value).toBe('blob:preview-1')
    expect(URL.createObjectURL).toHaveBeenCalledOnce()
    expect(preview.loading.value).toBe(false)
  })

  it('失败保留服务端文字诊断且不留下过时图片，旧失败不覆盖新成功', async () => {
    const { preview } = openPreview()
    preview.schedule(async () => {
      throw new Error('文本框 title：缺少字体字符')
    }, 0)
    vi.advanceTimersByTime(0)
    await settle()
    expect(preview.failure.value?.message).toBe('文本框 title：缺少字体字符')
    expect(preview.url.value).toBe('')
    let failOld!: (reason: Error) => void
    preview.schedule(
      () =>
        new Promise((_, reject) => {
          failOld = reject
        }),
      0,
    )
    vi.advanceTimersByTime(0)
    preview.schedule(async () => png(), 0)
    vi.advanceTimersByTime(0)
    await settle()
    failOld(new Error('旧预览失败'))
    await settle()
    expect(preview.failure.value).toBeUndefined()
    expect(preview.url.value).toBe('blob:preview-1')
  })

  it('离页释放已生成图片并取消待执行请求，迟到结果不再回填', async () => {
    const { preview, scope } = openPreview()
    preview.schedule(async () => png(), 0)
    vi.advanceTimersByTime(0)
    await settle()
    const neverRequested = vi.fn(async () => png())
    preview.schedule(neverRequested)
    scope.stop()
    vi.advanceTimersByTime(500)
    expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:preview-1')
    expect(neverRequested).not.toHaveBeenCalled()
    expect(preview.url.value).toBe('')
    expect(preview.loading.value).toBe(false)
  })

  it('非PNG响应不能显示为成功卡图', async () => {
    const { preview } = openPreview()
    preview.schedule(async () => new Blob(['{}'], { type: 'application/json' }), 0)
    vi.advanceTimersByTime(0)
    await settle()
    expect(preview.failure.value?.message).toContain('没有返回 PNG')
    expect(URL.createObjectURL).not.toHaveBeenCalled()
  })

  it('修改预览失败时保留图片但标为过期，拖动失效不会再发请求', async () => {
    const { preview } = openPreview()
    preview.schedule(async () => png(), 0)
    vi.advanceTimersByTime(0)
    await settle()
    preview.schedule(async () => {
      throw new Error('文本框 body 超出高度')
    }, 0)
    vi.advanceTimersByTime(0)
    await settle()
    expect(preview.url.value).toBe('blob:preview-1')
    expect(preview.stale.value).toBe(true)
    expect(preview.failure.value?.message).toContain('超出高度')
    const scheduled = vi.fn(async () => png())
    preview.schedule(scheduled)
    preview.invalidate()
    vi.advanceTimersByTime(500)
    expect(scheduled).not.toHaveBeenCalled()
    expect(preview.url.value).toBe('blob:preview-1')
    expect(preview.stale.value).toBe(true)
  })

  it('切换通联或失去权限立即清除旧图，正在返回的图也不能重新出现', async () => {
    const { preview } = openPreview()
    preview.schedule(async () => png(), 0)
    vi.advanceTimersByTime(0)
    await settle()
    let finish!: (value: Blob) => void
    preview.schedule(
      () =>
        new Promise((resolve) => {
          finish = resolve
        }),
      0,
    )
    vi.advanceTimersByTime(0)
    preview.clear()
    expect(preview.url.value).toBe('')
    expect(preview.stale.value).toBe(false)
    expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:preview-1')
    finish(png())
    await settle()
    expect(preview.url.value).toBe('')
    expect(URL.createObjectURL).toHaveBeenCalledOnce()
  })
})
