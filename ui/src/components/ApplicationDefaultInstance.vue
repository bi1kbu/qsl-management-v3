<script setup lang="ts">
import { Dialog, VAlert, VButton, VCard } from '@halo-dev/components'
import { computed, onMounted, ref } from 'vue'
import type { CallsignInstance, IncompleteInstance } from '../api'
import { applicationSettingsApi, type ApplicationSiteSettings } from '../application-settings-api'
import { writeFailure } from '../request-failure'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'
import RequestState from './RequestState.vue'

const props = defineProps<{ instances: CallsignInstance[]; incomplete: IncompleteInstance[] }>()
const request = useScopedRequest<ApplicationSiteSettings>()
const selected = ref('')
const baseline = ref('')
const dirty = computed(() => selected.value !== baseline.value)
const busy = ref(false)
const error = ref('')
const success = ref('')
const choices = computed(() => [
  ...props.instances.map((value) => ({
    value: value.callsignId,
    label: `${value.callsign} · ${value.callsignId}${value.blocked ? '（已封锁）' : ''}`,
  })),
  ...props.incomplete.map((value) => ({
    value: value.callsignId,
    label: `${value.callsign} · ${value.callsignId}（创建未完成）`,
  })),
])
useUnsavedForm(
  dirty,
  computed(() => busy.value || request.loading.value),
)
function accept(value: ApplicationSiteSettings) {
  request.data.value = value
  selected.value = value.effectiveCallsignId || ''
  baseline.value = selected.value
}
async function read() {
  if (busy.value) return
  error.value = ''
  success.value = ''
  const value = await request.run(applicationSettingsApi.site)
  if (value) accept(value)
}
function reload() {
  if (dirty.value)
    Dialog.warning({
      title: '重新读取默认呼号？',
      description: '尚未保存的选择会被替换。',
      showCancel: true,
      confirmText: '重新读取',
      cancelText: '保留选择',
      onConfirm: read,
    })
  else void read()
}
async function write(retry: boolean) {
  const current = request.data.value
  if (!current || busy.value || request.loading.value || (!retry && !selected.value)) return
  busy.value = true
  error.value = ''
  success.value = ''
  try {
    accept(
      await (retry
        ? applicationSettingsApi.retrySite()
        : applicationSettingsApi.saveSite(current.version, selected.value)),
    )
    success.value = retry ? '审计已补记。' : '默认申请呼号已保存。'
  } catch (cause) {
    error.value = writeFailure(cause).message
  } finally {
    busy.value = false
  }
}
onMounted(read)
</script>
<template>
  <VCard title="默认申请呼号">
    <RequestState
      :loading="request.loading.value"
      :failure="request.failure.value"
      @retry="reload"
    />
    <div class="qsl-space-y-3">
      <VAlert v-if="error" type="error" :title="error" :closable="false" />
      <VAlert v-if="success" type="success" :title="success" :closable="false" />
      <template v-if="request.data.value">
        <p class="qsl-text-sm qsl-text-gray-600">
          未指定呼号的线上换卡和 QSL
          申请链接使用此呼号。所选呼号未开放或已封锁时显示暂不可申请，不会换到其他呼号。
        </p>
        <FormKit
          v-model="selected"
          type="select"
          label="默认呼号实例"
          :options="[{ value: '', label: '请选择默认呼号', attrs: { disabled: true } }, ...choices]"
          :disabled="busy || request.data.value.auditPending"
        />
        <p v-if="request.data.value.automatic" class="qsl-text-xs qsl-text-gray-500">
          当前按首次由超管创建的实例确定；保存选择后固定使用所选实例。
        </p>
        <VAlert
          v-if="request.data.value.auditPending"
          type="warning"
          title="默认设置审计待补记，默认申请入口暂不可用"
          :closable="false"
        />
        <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
          <VButton
            type="secondary"
            class="btn-success"
            :loading="busy"
            :disabled="
              busy ||
              request.loading.value ||
              !selected ||
              request.data.value.auditPending ||
              (!dirty && !request.data.value.automatic)
            "
            @click="write(false)"
            >保存默认呼号</VButton
          >
          <VButton :disabled="busy || request.loading.value" @click="reload">重新读取</VButton>
          <VButton v-if="request.data.value.auditPending" :disabled="busy" @click="write(true)"
            >补记审计</VButton
          >
        </div>
      </template>
    </div>
  </VCard>
</template>
