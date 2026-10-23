<script setup lang="ts">
import { VAlert, VButton } from '@halo-dev/components'
import { computed, nextTick, ref, watch } from 'vue'
import { RouterLink } from 'vue-router'
import { api, writeFailure, type CallsignInstance, type RequestFailure } from '../api'
import { activityApi, type Activity } from '../activity-api'
import ActivityPicker from '../components/ActivityPicker.vue'
import QsoFieldsForm from '../components/QsoFieldsForm.vue'
import ReferencePendingNotice from '../components/ReferencePendingNotice.vue'
import RequestState from '../components/RequestState.vue'
import { emptyQso, qsoFormErrors } from '../qso-form'
import { createSubmission } from '../submission'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const form = ref(emptyQso(''))
const selectedActivity = ref<Activity>()
const activityRequest = useScopedRequest<Activity>()
const body = () => JSON.stringify({ form: form.value, activityId: selectedActivity.value?.id })
const initialBody = ref(body())
const dirty = computed(() => body() !== initialBody.value)
const saving = ref(false)
const busy = computed(() => saving.value || activityRequest.loading.value)
const activityUnavailable = computed(
  () =>
    Boolean(activityRequest.failure.value) ||
    !selectedActivity.value ||
    selectedActivity.value.deleted ||
    selectedActivity.value.auditPending,
)
const errors = ref<string[]>([])
const errorsElement = ref<HTMLElement>()
const savedId = ref('')
const savedAuditPending = ref(false)
const savedReferencePending = ref(false)
const savedReferenceWarnings = ref<string[]>([])
const submission = createSubmission()
useUnsavedForm(dirty, busy)
let requestedActivityId = props.instance.defaultActivity.activityId
let initialSelection = true

watch(activityRequest.failure, (value) => {
  if (value?.forbidden) emit('access-denied', value)
})

async function chooseActivity(activityId: string, initial = false) {
  if (busy.value) return
  requestedActivityId = activityId
  initialSelection = initial
  const item = await activityRequest.run(() =>
    activityApi.get(props.instance.callsignId, activityId),
  )
  if (!item) return
  selectedActivity.value = item
  if (initial) initialBody.value = body()
}
const reloadActivity = () => chooseActivity(requestedActivityId, initialSelection)
if (props.instance.permissions.p02Operate && !props.instance.blocked)
  void chooseActivity(requestedActivityId, true)

const activityCallsign = computed(() => {
  const suffix = selectedActivity.value?.callsignSuffix?.replace(/^\/+/, '')
  return suffix ? `${props.instance.callsign}/${suffix}` : props.instance.callsign
})

async function save() {
  if (
    busy.value ||
    activityUnavailable.value ||
    !props.instance.permissions.p02Operate ||
    props.instance.blocked
  )
    return
  errors.value = qsoFormErrors(form.value)
  if (errors.value.length) {
    await nextTick()
    errorsElement.value?.focus()
    return
  }
  saving.value = true
  savedId.value = ''
  const input = { ...form.value, activityId: selectedActivity.value?.id }
  try {
    const saved = await api.createQso(props.instance.callsignId, {
      ...input,
      requestId: submission.forBody(input),
    })
    savedId.value = saved.qsoId
    savedAuditPending.value = saved.auditPending
    savedReferencePending.value = saved.referencePending
    savedReferenceWarnings.value = saved.referenceWarnings
    submission.reset()
    form.value = emptyQso('')
    initialBody.value = body()
  } catch (error) {
    const failure = writeFailure(error)
    errors.value = [failure.message]
    if (failure.forbidden) emit('access-denied', failure)
    await nextTick()
    errorsElement.value?.focus()
  } finally {
    saving.value = false
  }
  // 上一条保存已完成；下一条单独读取最新活动，读取失败只暂停继续录入。
  if (savedId.value && input.activityId) await chooseActivity(input.activityId, true)
}
</script>

<template>
  <div class="qsl-max-w-5xl qsl-space-y-4">
    <p class="qsl-text-xs qsl-text-gray-500">
      活动：{{ selectedActivity?.name || instance.defaultActivity.name }} · 保存到
      {{ instance.callsign }}
    </p>
    <VAlert
      :closable="false"
      v-if="!instance.permissions.p02Operate || instance.blocked"
      type="info"
      title="当前业务无操作权限"
      description="当前账号可以查看通联记录，不能录入日志。"
    />
    <form v-else class="qsl-space-y-4" novalidate @submit.prevent="save">
      <RequestState
        :loading="activityRequest.loading.value"
        :failure="activityRequest.failure.value"
        @retry="reloadActivity"
      />
      <VAlert
        v-if="selectedActivity?.auditPending || selectedActivity?.deleted"
        :closable="false"
        type="warning"
        title="当前活动暂不可用于新日志"
        :description="
          selectedActivity.auditPending
            ? '活动审计待补记，请先前往活动详情补记审计，或选择其他活动。'
            : '活动已软删除，请选择其他活动。'
        "
      >
        <template #actions
          ><VButton
            :route="{
              name: 'QslActivityDetail',
              params: { activityId: selectedActivity.id },
              query: { callsignId: instance.callsignId },
            }"
            >查看活动处理状态</VButton
          ></template
        >
      </VAlert>
      <ActivityPicker
        :callsign-id="instance.callsignId"
        :selected-id="selectedActivity?.id"
        :disabled="busy"
        @select="chooseActivity"
        @access-denied="emit('access-denied', $event)"
      />
      <div v-if="selectedActivity && !activityUnavailable" class="qsl-space-y-2">
        <VButton
          size="sm"
          type="secondary"
          :disabled="busy"
          @click="form.stationCallsign = activityCallsign"
        >
          采用活动呼号：{{ activityCallsign }}
        </VButton>
        <p class="qsl-text-xs qsl-text-gray-500">
          活动只提供分类候选，不会自动填入通联。设备、天线、馈线、功率、城市和网格由您逐项选择。
        </p>
      </div>
      <VAlert
        :closable="false"
        v-if="savedId"
        :type="savedAuditPending ? 'warning' : 'success'"
        :title="savedAuditPending ? '通联已保存，审计待补记。' : '通联已保存。'"
        role="status"
      >
        <template #description>
          <p v-if="activityRequest.failure.value" class="qsl-mb-2 qsl-text-sm">
            本条通联已保存；下一条的活动资料尚未读取成功，请重新读取活动后继续录入。
          </p>
          <RouterLink
            :to="{
              name: 'QslQsoDetail',
              params: { qsoId: savedId },
              query: { callsignId: instance.callsignId },
            }"
            class="qsl-text-sm qsl-underline qsl-underline-offset-2"
            >查看已保存通联 →</RouterLink
          >
        </template>
      </VAlert>
      <ReferencePendingNotice
        v-if="savedId"
        :pending="savedReferencePending"
        :warnings="savedReferenceWarnings"
        :retrying="saving"
        :can-retry="false"
      />
      <div v-if="errors.length" ref="errorsElement" tabindex="-1">
        <VAlert :closable="false" type="error" title="请核对后重新保存" role="alert">
          <template #description>
            <ul class="qsl-list-disc qsl-space-y-1 qsl-pl-4">
              <li v-for="error in errors" :key="error">{{ error }}</li>
            </ul>
          </template>
        </VAlert>
      </div>
      <QsoFieldsForm
        v-model="form"
        :activity-candidates="selectedActivity?.candidates"
        :disabled="busy || activityUnavailable"
        reference-enabled
      />
      <div class="qsl-flex qsl-flex-wrap qsl-items-center qsl-gap-3">
        <VButton
          type="secondary"
          :loading="saving"
          :disabled="busy || activityUnavailable || !dirty"
          @click="save"
          >保存通联</VButton
        >
        <span class="qsl-text-xs qsl-text-gray-500">{{
          saving ? '正在保存，请等待结果。' : '保存后可继续录入；离开未保存内容前会再次提醒。'
        }}</span>
      </div>
    </form>
  </div>
</template>
