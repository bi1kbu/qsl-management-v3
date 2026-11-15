import { computed, onScopeDispose, shallowRef, watch, type WatchSource } from 'vue'

// A plugin page may contain several lists. They share only the current row identity.
const active = shallowRef<{ owner: symbol; id: string }>()

export function useListExpansion(source: WatchSource<unknown>) {
  const owner = Symbol()
  const expandedId = computed(() => (active.value?.owner === owner ? active.value.id : undefined))

  function close() {
    if (active.value?.owner === owner) active.value = undefined
  }

  function toggle(id: string) {
    if (expandedId.value === id) close()
    else active.value = { owner, id }
  }

  watch(source, close, { flush: 'sync' })
  onScopeDispose(close)
  return { expandedId, toggle }
}
