import { onScopeDispose, shallowRef } from 'vue'
import { requestFailure, type RequestFailure } from './request-failure'

// 切换实例或离开页面后，旧请求不再有权更新当前页面。
export function useScopedRequest<T>() {
  const data = shallowRef<T>()
  const loading = shallowRef(false)
  const failure = shallowRef<RequestFailure>()
  let revision = 0

  function clear() {
    revision++
    data.value = undefined
    failure.value = undefined
    loading.value = false
  }

  async function run(load: () => Promise<T>) {
    clear()
    const current = revision
    loading.value = true
    try {
      const result = await load()
      if (current === revision) {
        data.value = result
        return result
      }
    } catch (error) {
      if (current === revision) failure.value = requestFailure(error)
    } finally {
      if (current === revision) loading.value = false
    }
  }

  onScopeDispose(clear)
  return { data, loading, failure, clear, run }
}
