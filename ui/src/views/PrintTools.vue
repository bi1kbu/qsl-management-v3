<script setup lang="ts">
import type { CallsignInstance, RequestFailure } from '../api'
import PrintFileList from '../components/PrintFileList.vue'

defineProps<{ instance: CallsignInstance }>()
defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
</script>

<template>
  <div class="qsl-space-y-4">
    <PrintFileList
      v-for="kind in ['templates', 'printer-profiles'] as const"
      :key="`${instance.callsignId}:${kind}`"
      :kind="kind"
      :instance="instance"
      @access-denied="$emit('access-denied', $event)"
    />
  </div>
</template>
