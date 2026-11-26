import { computed, ref, shallowRef, watch } from 'vue'
import { useLiveUpdatePreference } from './use-live-update-preference'

interface UtcFields {
  date: string | null
  time?: string | null
}

export function useLiveUtcFields(
  read: () => UtcFields,
  apply: (date: string, time: string) => void,
  available: () => boolean,
) {
  const { enabled, setEnabled } = useLiveUpdatePreference()
  const paused = ref(false)
  const following = computed(() => enabled.value && !paused.value)
  const automatic = shallowRef<{ before: UtcFields; after: UtcFields }>()
  let applying = false

  // Automated values belong to the submitted record, but are not unsaved manual edits.
  function draftFields(): UtcFields {
    const current = read()
    const last = automatic.value
    return last && current.date === last.after.date && current.time === last.after.time
      ? last.before
      : current
  }

  function update() {
    if (!following.value || !available()) return
    const current = read()
    const now = new Date().toISOString()
    const date = now.slice(0, 10)
    const time = now.slice(11, 19)
    const after = current.time === undefined ? { date } : { date, time }
    if (current.date === after.date && current.time === after.time) return
    automatic.value = { before: draftFields(), after }
    applying = true
    try {
      apply(date, time)
    } finally {
      applying = false
    }
  }

  watch(
    [() => read().date, () => read().time],
    () => {
      if (!applying) paused.value = true
    },
    { flush: 'sync' },
  )
  watch(
    [following, available],
    ([active, editable], _, cleanup) => {
      if (!active || !editable) return
      update()
      const timer = setInterval(update, 1000)
      cleanup(() => clearInterval(timer))
    },
    { immediate: true, flush: 'post' },
  )

  return {
    following,
    paused: computed(() => enabled.value && paused.value),
    draftFields,
    update,
    pause: () => (paused.value = true),
    reset() {
      automatic.value = undefined
      paused.value = false
      update()
    },
    setFollowing(value: boolean) {
      paused.value = false
      setEnabled(value)
      update()
    },
  }
}
