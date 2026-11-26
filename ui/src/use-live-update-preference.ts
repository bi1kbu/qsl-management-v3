import { readonly, ref } from 'vue'

const storageKey = 'qsl-management.live-update'

function initialPreference() {
  try {
    return sessionStorage.getItem(storageKey) === 'on'
  } catch {
    return false
  }
}

const enabled = ref(initialPreference())

export function useLiveUpdatePreference() {
  function setEnabled(value: boolean) {
    enabled.value = value
    try {
      sessionStorage.setItem(storageKey, value ? 'on' : 'off')
    } catch {
      // The in-memory preference still applies when browser storage is unavailable.
    }
  }

  return { enabled: readonly(enabled), setEnabled }
}
