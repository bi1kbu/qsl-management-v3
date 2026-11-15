<script setup lang="ts">
import type { CallsignInstance, RequestFailure } from '../api'
import GrantManager from '../components/GrantManager.vue'
import GrantTargetSelector from '../components/GrantTargetSelector.vue'
defineProps<{ instance: CallsignInstance; useUserPicker?: boolean }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
</script>
<template>
  <GrantManager :instance="instance" @access-denied="emit('access-denied', $event)">
    <template #target="{ select, disabled, markDirty }"
      ><GrantTargetSelector
        :callsign-id="instance.callsignId"
        :use-user-picker="useUserPicker"
        :disabled="disabled"
        @select="select"
        @dirty="markDirty"
        @access-denied="emit('access-denied', $event)"
    /></template>
  </GrantManager>
</template>
