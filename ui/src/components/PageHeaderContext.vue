<script setup lang="ts">
import TimeDisplaySwitch from './TimeDisplaySwitch.vue'

withDefaults(defineProps<{ scope?: string }>(), { scope: '全站' })
</script>

<template>
  <div
    class="qsl-flex qsl-min-w-0 qsl-flex-wrap qsl-items-center qsl-justify-between qsl-gap-2 sm:qsl-justify-end sm:qsl-gap-3"
  >
    <TimeDisplaySwitch />
    <slot name="callsign">
      <span class="qsl-text-xs qsl-text-gray-500">范围：{{ scope }}</span>
    </slot>
  </div>
</template>
