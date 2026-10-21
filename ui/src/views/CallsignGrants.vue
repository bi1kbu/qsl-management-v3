<script setup lang="ts">
import type { CallsignInstance, RequestFailure } from '../api'
import GrantManager from '../components/GrantManager.vue'
import GrantTargetSelector from '../components/GrantTargetSelector.vue'
defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
</script>
<template>
  <GrantManager :instance="instance" @access-denied="emit('access-denied', $event)">
    <template #target="{ select, disabled }"
      ><GrantTargetSelector
        :callsign-id="instance.callsignId"
        :disabled="disabled"
        @select="select"
        @access-denied="emit('access-denied', $event)"
    /></template>
  </GrantManager>
</template>
