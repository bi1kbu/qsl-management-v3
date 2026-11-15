<script setup lang="ts">
import { ref, watch } from 'vue'

const props = withDefaults(defineProps<{ loading: boolean; label?: string }>(), {
  label: '正在加载…',
})
const visible = ref(false)
watch(
  () => props.loading,
  (loading, _, onCleanup) => {
    visible.value = false
    if (loading) {
      const timer = window.setTimeout(() => (visible.value = true), 200)
      onCleanup(() => window.clearTimeout(timer))
    }
  },
  { immediate: true },
)
</script>

<template>
  <div
    v-if="loading"
    class="qsl-min-h-5 qsl-text-sm qsl-text-gray-500"
    role="status"
    aria-live="polite"
    :aria-busy="loading"
  >
    <span v-if="visible">{{ label }}</span>
  </div>
</template>
