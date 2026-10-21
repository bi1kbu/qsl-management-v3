<script setup lang="ts">
import { VAlert } from '@halo-dev/components'
import type { CallsignInstance } from '../api'
import AuditLog from '../components/AuditLog.vue'

defineProps<{ instance: CallsignInstance }>()
</script>

<template>
  <div class="qsl-space-y-4">
    <p class="qsl-text-sm">{{ instance.callsign }} · 本实例操作审计</p>
    <AuditLog
      v-if="instance.permissions.readAudit"
      :key="instance.callsignId"
      :callsign-id="instance.callsignId"
    />
    <VAlert
      v-else
      :closable="false"
      type="warning"
      title="无权查看本实例审计"
      description="仅当前有效所有者及超管可查看。普通共享授权不包含审计权限。"
    />
  </div>
</template>
