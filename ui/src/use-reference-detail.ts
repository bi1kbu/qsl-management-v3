import { ref } from 'vue'
import { Toast } from '@halo-dev/components'
import { requestFailure, writeFailure } from './request-failure'
import { useScopedRequest } from './use-scoped-request'

// 档案与型号的所有人工修改采用同一版本冲突和权限撤销处理。
export function useReferenceDetail<T>(read: () => Promise<T>) {
  const record = useScopedRequest<T>()
  const busy = ref(false)
  const error = ref('')
  const load = () => record.run(read)
  async function refresh() {
    if (busy.value) return
    busy.value = true
    try {
      record.data.value = await read()
      record.failure.value = undefined
      error.value = ''
    } catch (cause) {
      record.clear()
      record.failure.value = requestFailure(cause)
    } finally {
      busy.value = false
    }
  }
  async function perform(action: () => Promise<T>): Promise<boolean> {
    if (busy.value) return false
    busy.value = true
    error.value = ''
    try {
      record.data.value = await action()
      Toast.success('资料已保存。')
      return true
    } catch (cause) {
      const failure = writeFailure(cause)
      error.value = failure.message
      if (failure.forbidden) {
        record.clear()
        record.failure.value = failure
      } else if (failure.status === 409) {
        error.value += ' 已重新读取当前记录，请核对后再保存；本次输入仍保留。'
        try {
          record.data.value = await read()
        } catch (readCause) {
          const readFailure = requestFailure(readCause)
          record.clear()
          record.failure.value = readFailure
        }
      }
      return false
    } finally {
      busy.value = false
    }
  }
  return { ...record, busy, error, load, refresh, perform }
}
