import { onScopeDispose, shallowRef } from 'vue'
import { requestFailure, type RequestFailure } from './request-failure'

/** Keep same-QSO pixels during edits, explicitly stale; callers clear when identity or access changes. */
export function useEqslPreview() {
  const url = shallowRef('')
  const loading = shallowRef(false)
  const updating = shallowRef(false)
  const stale = shallowRef(false)
  const failure = shallowRef<RequestFailure>()
  let revision = 0
  let controller: AbortController | undefined
  let timer: ReturnType<typeof setTimeout> | undefined

  function invalidate() {
    revision++
    controller?.abort()
    controller = undefined
    if (timer) clearTimeout(timer)
    timer = undefined
    stale.value = Boolean(url.value)
    failure.value = undefined
    loading.value = false
    updating.value = false
  }

  function clear() {
    invalidate()
    if (url.value) URL.revokeObjectURL(url.value)
    url.value = ''
    stale.value = false
  }

  function schedule(load: (signal: AbortSignal) => Promise<Blob>, delay = 300) {
    invalidate()
    const current = revision
    const request = new AbortController()
    controller = request
    updating.value = true
    timer = setTimeout(async () => {
      timer = undefined
      loading.value = true
      try {
        const blob = await load(request.signal)
        if (current !== revision) return
        if (blob.type !== 'image/png') throw new Error('预览没有返回 PNG 图片，请重新生成。')
        const nextUrl = URL.createObjectURL(blob)
        const previousUrl = url.value
        url.value = nextUrl
        stale.value = false
        if (previousUrl) URL.revokeObjectURL(previousUrl)
      } catch (error) {
        if (current === revision) failure.value = requestFailure(error)
      } finally {
        if (current === revision) {
          loading.value = false
          updating.value = false
        }
      }
    }, delay)
  }

  onScopeDispose(clear)
  return { url, loading, updating, stale, failure, clear, invalidate, schedule }
}
