<script setup lang="ts">
import type { api, RequestFailure } from '../api'
import AuditLog from '../components/AuditLog.vue'

defineProps<{ instances: Awaited<ReturnType<typeof api.instances>> }>()
defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
</script>

<template>
  <AuditLog :instances="instances" @access-denied="(failure) => $emit('access-denied', failure)" />
</template>
