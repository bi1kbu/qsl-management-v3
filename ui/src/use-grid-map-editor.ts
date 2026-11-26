import { computed, onScopeDispose, ref } from 'vue'
import { gridMapSettingsApi, type GridMapSettings } from './grid-map-api'
import { writeFailure } from './request-failure'
import { useScopedRequest } from './use-scoped-request'

export function useGridMapEditor(callsignId: string | null) {
  const request = useScopedRequest<GridMapSettings>()
  const draft = ref(false)
  const busy = ref(false)
  const error = ref('')
  const needsReload = ref(false)
  const attemptedWrite = ref(false)
  const dirty = computed(() => !!request.data.value && draft.value !== request.data.value.value)
  let active = true
  onScopeDispose(() => {
    active = false
  })

  async function read() {
    if (busy.value || request.loading.value) return
    error.value = ''
    const current = await request.run(() => gridMapSettingsApi.get(callsignId))
    if (current) {
      draft.value = current.value
      needsReload.value = false
    }
  }

  async function write(retry = false) {
    const current = request.data.value
    if (
      !current ||
      busy.value ||
      request.loading.value ||
      !current.canManage ||
      needsReload.value ||
      (retry ? !current.auditPending : current.auditPending || !dirty.value)
    )
      return false
    busy.value = true
    attemptedWrite.value = true
    error.value = ''
    try {
      const result = await (retry
        ? gridMapSettingsApi.retry(callsignId)
        : gridMapSettingsApi.save(callsignId, current.version, draft.value))
      if (!active) return false
      request.data.value = result
      draft.value = result.value
      return true
    } catch (cause) {
      if (!active) return false
      const failure = writeFailure(cause)
      error.value = failure.message
      needsReload.value = true
      if (failure.forbidden) {
        request.clear()
        draft.value = false
        request.failure.value = failure
      }
      return false
    } finally {
      if (active) busy.value = false
    }
  }
  return { request, draft, busy, error, dirty, needsReload, attemptedWrite, read, write }
}
