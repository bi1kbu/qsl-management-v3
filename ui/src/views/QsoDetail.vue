<script setup lang="ts">
import { Toast, VAlert, VButton, VCard } from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { api, writeFailure, type CallsignInstance, type Qso, type RequestFailure } from '../api'
import AuditPendingNotice from '../components/AuditPendingNotice.vue'
import AuditObjectPanel from '../components/AuditObjectPanel.vue'
import QsoDetails from '../components/QsoDetails.vue'
import ReferencePendingNotice from '../components/ReferencePendingNotice.vue'
import RequestState from '../components/RequestState.vue'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const qsoId = computed(() => String(route.params.qsoId))
const { data, loading, failure, run } = useScopedRequest<Qso>()
const retrying = ref(false)
const auditError = ref('')
const load = () => run(() => api.qso(props.instance.callsignId, qsoId.value))
watch(qsoId, load, { immediate: true })
watch(failure, (value) => {
  if (value?.forbidden) emit('access-denied', value)
})
useUnsavedForm(ref(false), retrying)

async function retryAudit() {
  if (retrying.value || !props.instance.permissions.p02AuditRecovery) return
  retrying.value = true
  auditError.value = ''
  try {
    data.value = await api.retryQsoAudit(props.instance.callsignId, qsoId.value)
    Toast.success('审计已补记。')
  } catch (error) {
    const result = writeFailure(error)
    auditError.value = result.message
    if (result.forbidden) emit('access-denied', result)
  } finally {
    retrying.value = false
  }
}

async function resumeReference() {
  if (retrying.value || !props.instance.permissions.p02Operate || props.instance.blocked) return
  retrying.value = true
  auditError.value = ''
  try {
    data.value = await api.resumeQsoReference(props.instance.callsignId, qsoId.value)
  } catch (error) {
    const result = writeFailure(error)
    auditError.value = result.message
    if (result.forbidden) emit('access-denied', result)
  } finally {
    retrying.value = false
  }
}
</script>

<template>
  <div class="qsl-space-y-4">
    <RequestState :loading="loading" :failure="failure" @retry="load" />
    <template v-if="data">
      <AuditPendingNotice
        :pending="data.auditPending"
        :retrying="retrying"
        :can-retry="instance.permissions.p02AuditRecovery"
        @retry="retryAudit"
      />
      <ReferencePendingNotice
        :pending="data.referencePending"
        :warnings="data.referenceWarnings"
        :retrying="retrying"
        :can-retry="instance.permissions.p02Operate && !instance.blocked"
        @retry="resumeReference"
      />
      <VAlert
        v-if="auditError"
        :closable="false"
        type="error"
        title="请核对补记结果"
        :description="auditError"
        role="alert"
      >
        <template #actions><VButton :disabled="retrying" @click="load">重新读取</VButton></template>
      </VAlert>
      <VCard title="通联详情">
        <template #actions>
          <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
            <VButton
              v-if="instance.permissions.p03Operate"
              :disabled="retrying || data.auditPending"
              :route="{ name: 'QslCardCreate', query: { callsignId: instance.callsignId, qsoId } }"
              >为此通联创建 QSL 卡片</VButton
            >
            <VButton
              v-if="instance.permissions.p02Operate"
              type="secondary"
              :disabled="retrying || data.auditPending || data.referencePending"
              :route="{
                name: 'QslQsoEdit',
                params: { qsoId },
                query: { callsignId: instance.callsignId, page: route.query.page },
              }"
              >编辑通联</VButton
            >
          </div>
        </template>
        <QsoDetails :qso="data" />
        <template #footer
          ><p class="qsl-text-xs qsl-text-gray-500">
            当前通联事实与已创建的卡片快照独立保存。更正通联不会改变已有卡片内容。
          </p></template
        >
      </VCard>
      <AuditObjectPanel
        :callsign-id="instance.callsignId"
        resource="Qso"
        :object-id="qsoId"
        :can-read="instance.permissions.readAudit"
      />
    </template>
    <VButton
      :disabled="retrying"
      :route="{
        name: 'QslQsoRecords',
        query: { callsignId: instance.callsignId, page: route.query.page },
      }"
      >返回通联记录</VButton
    >
  </div>
</template>
