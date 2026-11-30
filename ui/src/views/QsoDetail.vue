<script setup lang="ts">
import { Toast, VAlert, VButton, VCard } from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import {
  api,
  writeFailure,
  type CallsignInstance,
  type QsoRecord,
  type RequestFailure,
} from '../api'
import AuditPendingNotice from '../components/AuditPendingNotice.vue'
import AuditObjectPanel from '../components/AuditObjectPanel.vue'
import QsoIncompleteNotice from '../components/QsoIncompleteNotice.vue'
import { qsoToForm } from '../qso-form'
import QsoDetails from '../components/QsoDetails.vue'
import QsoTags from '../components/QsoTags.vue'
import QsoElectronicCards from '../components/QsoElectronicCards.vue'
import QsoActions from '../components/QsoActions.vue'
import QsoSources from '../components/QsoSources.vue'
import ReferencePendingNotice from '../components/ReferencePendingNotice.vue'
import RequestState from '../components/RequestState.vue'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const qsoId = computed(() => String(route.params.qsoId))
const { data, loading, failure, run } = useScopedRequest<QsoRecord>()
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
    await load()
  } catch (error) {
    const result = writeFailure(error)
    auditError.value = result.message
    if (result.forbidden) emit('access-denied', result)
  } finally {
    retrying.value = false
  }
}

async function resumeReference() {
  if (
    retrying.value ||
    !props.instance.permissions.p02Operate ||
    props.instance.blocked ||
    data.value?.deleted
  )
    return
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
      <QsoIncompleteNotice :input="qsoToForm(data)" />
      <ReferencePendingNotice
        :pending="data.referencePending"
        :warnings="data.referenceWarnings"
        :retrying="retrying"
        :can-retry="instance.permissions.p02Operate && !instance.blocked && !data.deleted"
        @retry="resumeReference"
      />
      <VAlert v-if="data.importOrigin" :closable="false" type="info" title="此通联来自 ADIF 导入">
        <p class="qsl-break-words qsl-text-sm">
          原文件：{{ data.importOrigin.filename }} · 原记录：{{ data.importOrigin.recordNumber }}
          <span v-if="data.importOrigin.sourceSoftware">
            · 来源软件：{{ data.importOrigin.sourceSoftware }}</span
          >
        </p>
        <template #actions>
          <VButton
            type="secondary"
            size="sm"
            :route="{
              name: 'QslQsoImportDetail',
              params: { batchId: data.importOrigin.batchId },
              query: { callsignId: instance.callsignId },
            }"
            >查看导入批次与原件</VButton
          >
        </template>
      </VAlert>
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
      <VAlert
        v-if="data.unavailableTagSources?.length"
        :closable="false"
        type="warning"
        title="部分通联标签暂不可用"
        :description="data.unavailableTagSources.join('、')"
      />
      <VCard title="通联详情">
        <template #actions>
          <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
            <VButton
              v-if="instance.permissions.p03Operate && !data.deleted"
              type="secondary"
              :disabled="retrying || data.auditPending || data.referencePending || instance.blocked"
              :route="{
                name: 'QslEqslBuild',
                query: { callsignId: instance.callsignId, qsoId: data.qsoId },
              }"
              >制作电子卡</VButton
            >
            <VButton
              v-if="instance.permissions.p03Operate && !data.deleted"
              :disabled="retrying || data.auditPending || data.cardSuppressed || instance.blocked"
              :route="{
                name: 'QslCardCreate',
                query: { ...route.query, callsignId: instance.callsignId, qsoId },
              }"
              >为此通联创建纸质 QSL 卡片</VButton
            >
            <VButton
              v-if="instance.permissions.p02Operate && !data.deleted"
              type="secondary"
              :disabled="retrying || data.auditPending || data.referencePending || instance.blocked"
              :route="{
                name: 'QslQsoEdit',
                params: { qsoId },
                query: { ...route.query, callsignId: instance.callsignId },
              }"
              >编辑通联</VButton
            >
          </div>
        </template>
        <QsoDetails :qso="data" />
        <QsoTags
          v-if="data.activityTags?.length || data.dynamicTags?.length"
          :activity-tags="data.activityTags"
          :dynamic-tags="data.dynamicTags"
          class="qsl-mt-3"
          aria-label="自定义标签"
        />
        <QsoActions
          :instance="instance"
          :qso="data"
          @updated="load"
          @access-denied="$emit('access-denied', $event)"
          @refresh="load"
        />
      </VCard>
      <QsoElectronicCards
        :instance="instance"
        :qso-id="data.qsoId"
        @access-denied="emit('access-denied', $event)"
      />
      <QsoSources
        :callsign-id="instance.callsignId"
        :qso-id="qsoId"
        @access-denied="emit('access-denied', $event)"
      />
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
        query: { ...route.query, callsignId: instance.callsignId },
      }"
      >返回通联记录</VButton
    >
  </div>
</template>
