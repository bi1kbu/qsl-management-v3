<script setup lang="ts">
import { Dialog, VAlert, VButton, VCard } from '@halo-dev/components'
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { gridMapPath } from '../grid-map-api'
import GridMapSettingsDialog from './GridMapSettingsDialog.vue'
import type { RequestFailure } from '../api'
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
const mapEditing = ref(false)
const router = useRouter()
const mapLink = gridMapPath(router.options.history.base, 'all')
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
  computed(() => busy.value || request.loading.value || mapEditing.value),
)
async function closeMapSettings(refresh: boolean) {
  mapEditing.value = false
  if (refresh && !dirty.value) await read()
}
function mapDenied(failure: RequestFailure) {
  mapEditing.value = false
  request.clear()
  request.failure.value = failure
}
function openMapSettings() {
  if (!dirty.value && !busy.value && !request.loading.value) mapEditing.value = true
}

function accept(value: ApplicationSiteSettings) {
  request.data.value = value
  selected.value = value.effectiveCallsignId || ''
  baseline.value = selected.value
}
async function read() {
  if (busy.value || mapEditing.value) return
  error.value = ''
  success.value = ''
  const value = await request.run(applicationSettingsApi.site)
  if (value) accept(value)
}
function reload() {
  if (mapEditing.value) return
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
  if (
    !current ||
    busy.value ||
    request.loading.value ||
    mapEditing.value ||
    (!retry && !selected.value)
  )
    return
  busy.value = true
  error.value = ''
  success.value = ''
  try {
    accept(
      await (retry
        ? applicationSettingsApi.retrySite()
        : applicationSettingsApi.saveSite(current.version, selected.value)),
    )
    success.value = retry ? '审计已补记。' : '站点默认呼号已保存。'
  } catch (cause) {
    error.value = writeFailure(cause).message
  } finally {
    busy.value = false
  }
}
onMounted(read)
</script>
<template>
  <VCard title="站点默认呼号">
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
          未指定呼号的线上换卡、QSL申请和 /gridmap
          地图入口使用此呼号。所选呼号对应功能未开放或已封锁时显示不可用，不会换到其他呼号。
        </p>
        <FormKit
          v-model="selected"
          type="select"
          label="默认呼号实例"
          :options="[{ value: '', label: '请选择默认呼号', attrs: { disabled: true } }, ...choices]"
          :disabled="busy || mapEditing || request.data.value.auditPending"
        />
        <p v-if="request.data.value.automatic" class="qsl-text-xs qsl-text-gray-500">
          当前按首次由超管创建的实例确定；保存选择后固定使用所选实例。
        </p>
        <VAlert
          v-if="request.data.value.auditPending"
          type="warning"
          title="站点设置审计待补记，请先完成补记"
          :closable="false"
        />
        <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
          <VButton
            type="secondary"
            class="btn-success"
            :loading="busy"
            :disabled="
              busy ||
              mapEditing ||
              request.loading.value ||
              !selected ||
              request.data.value.auditPending ||
              (!dirty && !request.data.value.automatic)
            "
            @click="write(false)"
            >保存默认呼号</VButton
          >
          <VButton :disabled="busy || request.loading.value || mapEditing" @click="reload"
            >重新读取</VButton
          >
          <VButton
            v-if="request.data.value.auditPending"
            :disabled="busy || mapEditing"
            @click="write(true)"
            >补记审计</VButton
          >
        </div>
      </template>
    </div>
  </VCard>
  <VCard v-if="request.data.value" title="全站网格地图">
    <div class="qsl-space-y-3">
      <a
        :href="mapLink"
        target="_blank"
        rel="noopener noreferrer"
        class="qsl-break-all qsl-text-sm qsl-text-blue-600"
        >{{ mapLink }}</a
      >
      <p class="qsl-text-sm qsl-text-gray-600">
        直接累计各实例的通联记录，包含关闭单实例地图或已封锁的实例。默认只展示网格和数量，是否显示对方呼号由超管设置。
      </p>
      <VButton
        :disabled="dirty || busy || request.loading.value || mapEditing"
        @click="openMapSettings"
        >全站地图设置</VButton
      >
      <p v-if="dirty" class="qsl-text-sm qsl-text-gray-500">
        请先保存或放弃默认呼号修改，再编辑全站地图设置。
      </p>
    </div>
  </VCard>
  <GridMapSettingsDialog
    v-if="mapEditing"
    :callsign-id="null"
    @close="closeMapSettings"
    @access-denied="mapDenied"
  />
</template>
