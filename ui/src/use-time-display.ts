import { computed, readonly, ref } from 'vue'
import type { TimeDisplayMode } from './time-display'

const storageKey = 'qsl-management.time-display'

function initialMode(): TimeDisplayMode {
  try {
    return localStorage.getItem(storageKey) === 'local' ? 'local' : 'utc'
  } catch {
    // Browser privacy settings may block this optional preference; display stays usable.
    return 'utc'
  }
}

// Shared only by this plugin; persisted data is just "utc" or "local".
const mode = ref<TimeDisplayMode>(initialMode())

export function useTimeDisplay() {
  const localTimeZone = Intl.DateTimeFormat().resolvedOptions().timeZone
  const timeZone = computed(() => (mode.value === 'utc' ? 'UTC' : localTimeZone))
  const label = computed(() => (mode.value === 'utc' ? 'UTC' : `本地 · ${localTimeZone}`))
  return {
    mode: readonly(mode),
    timeZone,
    label,
    setMode: (next: TimeDisplayMode) => {
      mode.value = next
      try {
        localStorage.setItem(storageKey, next)
      } catch {
        // A storage failure must not prevent switching the current display.
      }
    },
  }
}
