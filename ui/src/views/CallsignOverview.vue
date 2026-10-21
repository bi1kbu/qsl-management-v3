<script setup lang="ts">
import { VAlert, VButton, VCard } from '@halo-dev/components'
import type { CallsignInstance } from '../api'
import CallsignSummary from '../components/CallsignSummary.vue'

defineProps<{ instance: CallsignInstance }>()
</script>

<template>
  <div class="qsl-space-y-4">
    <VAlert
      v-if="instance.auditPending"
      :closable="false"
      type="warning"
      title="本实例资料存在待补审计"
      description="请前往基本资料核对并补记后继续修改。"
    />
    <VCard :title="`${instance.callsign} · 基本资料摘要`">
      <template #actions>
        <VButton
          v-if="instance.permissions.readAudit"
          :route="{ name: 'QslCallsignAudit', query: { callsignId: instance.callsignId } }"
          >呼号日志</VButton
        >
        <VButton
          v-if="instance.permissions.manageGrants"
          :route="{ name: 'QslCallsignGrants', query: { callsignId: instance.callsignId } }"
          >共享授权</VButton
        >
        <VButton :route="{ name: 'QslCallsignProfile', query: { callsignId: instance.callsignId } }"
          >基本资料</VButton
        >
      </template>
      <CallsignSummary :instance="instance" />
      <template #footer
        ><p class="qsl-text-xs qsl-text-gray-500">
          资料变更不改写已有通联事实或卡片快照；实例 ID 始终保持不变。
        </p></template
      >
    </VCard>
  </div>
</template>
