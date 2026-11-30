import { computed, ref } from 'vue'
import { useScopedRequest } from './use-scoped-request'

export function useEqslTemplateJson<Result>(current: () => unknown) {
  const formatted = computed(() => JSON.stringify(current(), null, 2))
  const draft = ref<string | null>(null)
  const applied = ref(false)
  const request = useScopedRequest<Result>()
  const text = computed({
    get: () => draft.value ?? formatted.value,
    set: (value: string) => {
      if (value === (draft.value ?? formatted.value)) return
      draft.value = value === formatted.value ? null : value
      request.clear()
      applied.value = false
    },
  })

  function reset() {
    draft.value = null
    applied.value = false
    request.clear()
  }

  return {
    text,
    dirty: computed(() => draft.value !== null),
    busy: request.loading,
    failure: request.failure,
    applied,
    reset,
    validate: (validate: (text: string) => Promise<Result>) =>
      request.run(() => validate(text.value)),
    accept: () => {
      reset()
      applied.value = true
    },
  }
}
