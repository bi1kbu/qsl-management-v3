<script setup lang="ts">
import { VAlert, VButton, VCard } from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { auditObjectPanelKey } from '../audit-query'
import AuditLog from './AuditLog.vue'

const props = defineProps<{
  callsignId: string
  resource: string
  objectId: string
  canRead: boolean
}>()
const route = useRoute()
const router = useRouter()
const denied = ref(false)
const panelKey = computed(() => auditObjectPanelKey(props.callsignId, props))
// Both page layouts revalidate access and remount children on query navigation.
// Keep expansion in the URL, scoped to this exact instance and object.
const expanded = computed(() => route.query.auditOpen === panelKey.value && !denied.value)
function toggle() {
  const open = !expanded.value
  denied.value = false
  void router.replace({ query: { ...route.query, auditOpen: open ? panelKey.value : undefined } })
}
function accessDenied() {
  // Close locally: rewriting the URL would remount and retry the forbidden request.
  denied.value = true
}
watch(
  [() => props.callsignId, () => props.resource, () => props.objectId, () => props.canRead],
  () => {
    denied.value = false
  },
)
</script>

<template>
  <VCard v-if="canRead" title="对应操作审计">
    <p class="qsl-mb-3 qsl-text-xs qsl-text-gray-500">
      按当前实例与业务对象核查保留中的操作记录；审计前后值不代表当前业务内容。
    </p>
    <VButton size="sm" @click="toggle">{{ expanded ? '收起操作审计' : '查看操作审计' }}</VButton>
    <VAlert
      v-if="denied"
      class="qsl-mt-4"
      :closable="false"
      type="warning"
      title="无权查看此对象审计"
      description="审计资格可能已变化，业务事实仍按其独立读取结果展示。"
    />
    <AuditLog
      v-if="expanded && !denied"
      class="qsl-mt-4"
      :callsign-id="callsignId"
      :object="{ resource, objectId }"
      @access-denied="accessDenied"
    />
  </VCard>
</template>
