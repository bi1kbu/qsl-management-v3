<script setup lang="ts">
import TimeDisplaySwitch from './TimeDisplaySwitch.vue'

withDefaults(defineProps<{ scope?: string }>(), { scope: '全站' })
</script>

<template>
  <div class="qsl-flex qsl-min-w-0 qsl-flex-wrap qsl-items-center qsl-justify-end qsl-gap-3">
    <slot name="activity" />
    <TimeDisplaySwitch />
    <slot name="callsign">
      <span class="qsl-text-xs qsl-text-gray-500">范围：{{ scope }}</span>
    </slot>
  </div>
</template>
