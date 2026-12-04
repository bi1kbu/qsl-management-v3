<script setup lang="ts">
import TableSortHeader from '../components/TableSortHeader.vue'
import { useTableSort } from '../table-order'
import { VAlert, VButton, VModal } from '@halo-dev/components'
import { computed, nextTick, provide, ref, watch } from 'vue'
import { RouterLink } from 'vue-router'
import {
  api,
  writeFailure,
  type CallsignInstance,
  type QsoInput,
  type RequestFailure,
} from '../api'
import { activityApi, type Activity } from '../activity-api'
import {
  contestCoreFields,
  contestDefaultChanges,
  entryTimeMinutes,
  isContestCoreField,
  regularPresetDefaultChanges,
  type EntryDefaultChange,
} from '../activity-form-defaults'
import { entryFieldValue, submittedEntryValues, writeEntryField } from '../contest-entry-fields'
import { entryEquipmentSuggestions, useEntryEquipmentSuggestions } from '../entry-equipment-catalog'
import QsoCallStack from '../components/QsoCallStack.vue'
import QsoEntrySettings from '../components/QsoEntrySettings.vue'
import QsoFieldsForm from '../components/QsoFieldsForm.vue'
import ReferencePendingNotice from '../components/ReferencePendingNotice.vue'
import RequestState from '../components/RequestState.vue'
import { emptyQso, qsoFormErrors } from '../qso-form'
import { createSubmission } from '../submission'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'
import { useLiveUtcFields } from '../use-live-utc-fields'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
provide(
  entryEquipmentSuggestions,
  useEntryEquipmentSuggestions(
    () => props.instance.permissions.p02Operate && !props.instance.blocked,
  ),
)
const form = ref(emptyQso(''))
const extraValues = ref<Record<string, string>>({})
const edition = ref<'standard' | 'full'>('standard')
const stackEnabled = ref(false)
const stackedCalls = ref(Array.from({ length: 10 }, () => ''))
const adoptedCall = ref<{ index: number; call: string; draft: string }>()
const selectedActivity = ref<Activity>()
const activityMode = computed(() => selectedActivity.value?.mode ?? 'REGULAR')
const contest = computed(() => activityMode.value === 'CONTEST')
const completeRegularForm = computed(() => !contest.value && edition.value === 'full')
const entryPreset = computed(() =>
  contest.value ? selectedActivity.value?.contestPreset : selectedActivity.value?.regularPreset,
)
const entryFields = computed(
  () => entryPreset.value?.fields.filter(({ adifKey }) => !isContestCoreField(adifKey)) ?? [],
)
const presetValues = computed<Record<string, string>>({
  get: () =>
    Object.fromEntries(
      entryFields.value.map(({ adifKey }) => [
        adifKey,
        entryFieldValue(form.value, extraValues.value, adifKey),
      ]),
    ),
  set: (values) => {
    for (const { adifKey } of entryFields.value) {
      const changed = values[adifKey]
      if (
        changed !== undefined &&
        changed !== entryFieldValue(form.value, extraValues.value, adifKey)
      )
        writeEntryField(form.value, extraValues.value, adifKey, changed)
    }
  },
})
const presetRefreshRequired = ref(false)
const activityRequest = useScopedRequest<Activity>()
const saving = ref(false)
const hasContactCall = computed(() => Boolean(form.value.call.trim()))
const liveTime = useLiveUtcFields(
  () => ({ date: form.value.qsoDate, time: form.value.timeOn }),
  (date, time) => Object.assign(form.value, { qsoDate: date, timeOn: time }),
  () =>
    !hasContactCall.value &&
    !saving.value &&
    props.instance.permissions.p02Operate &&
    !props.instance.blocked,
)
const body = () => {
  const { date, time } = liveTime.draftFields()
  return JSON.stringify({
    form: { ...form.value, band: '', qsoDate: date, timeOn: time },
    extraValues: extraValues.value,
    activityId: selectedActivity.value?.id,
  })
}
const initialBody = ref(body())
const dirty = computed(() => body() !== initialBody.value)
const pendingDefaults = ref<EntryDefaultChange[]>([])
const defaultsOrder = useTableSort(() => pendingDefaults.value, { field: (change) => change.field })
function defaultValueText(change: EntryDefaultChange, value: string) {
  return change.field === 'timeOn' || change.field === 'TIME_OFF' ? entryTimeMinutes(value) : value
}
const busy = computed(
  () => saving.value || activityRequest.loading.value || pendingDefaults.value.length > 0,
)
const activityUnavailable = computed(
  () =>
    Boolean(activityRequest.failure.value) ||
    !selectedActivity.value ||
    selectedActivity.value.deleted ||
    selectedActivity.value.auditPending ||
    !entryPreset.value ||
    presetRefreshRequired.value,
)
const entryDisabled = computed(() => busy.value || activityUnavailable.value)
const errors = ref<string[]>([])
const errorsElement = ref<HTMLElement>()
const savedId = ref('')
const savedAuditPending = ref(false)
const savedReferencePending = ref(false)
const savedReferenceWarnings = ref<string[]>([])
const submission = createSubmission()
useUnsavedForm(
  computed(() => dirty.value || stackedCalls.value.some((call) => call.trim())),
  busy,
)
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
  if (presetRefreshRequired.value) errors.value = []
  presetRefreshRequired.value = false
  if (!item.deleted && !item.auditPending) {
    const time = liveTime.draftFields()
    const draft = { ...form.value, qsoDate: time.date ?? '', timeOn: time.time ?? '' }
    const planChanges =
      item.mode === 'CONTEST' ? contestDefaultChanges : regularPresetDefaultChanges
    const changes = planChanges(
      draft,
      presetValues.value,
      props.instance.callsign,
      item,
      entryPreset.value?.fields ?? [],
    )
    for (const change of changes.empty) applyDefault(change)
    for (const change of changes.conflicts) {
      if (change.field === 'stationCallsign') applyDefault(change)
    }
    const hiddenFields = new Set(
      entryFields.value.filter(({ hidden }) => hidden).map(({ adifKey }) => adifKey),
    )
    pendingDefaults.value = changes.conflicts.filter(
      (change) =>
        change.field !== 'stationCallsign' &&
        (completeRegularForm.value ||
          !('contestDetail' in change) ||
          !hiddenFields.has(change.field)),
    )
  }
  if (initial) initialBody.value = body()
}
const reloadActivity = () => chooseActivity(requestedActivityId, initialSelection)
if (props.instance.permissions.p02Operate && !props.instance.blocked)
  void chooseActivity(requestedActivityId, true)

function acceptDefaults() {
  for (const change of pendingDefaults.value) applyDefault(change)
  pendingDefaults.value = []
}

function applyDefault(change: EntryDefaultChange) {
  if ('contestDetail' in change)
    writeEntryField(form.value, extraValues.value, change.field, change.after)
  else form.value[change.field] = change.after
}

function createInput(): QsoInput {
  if (completeRegularForm.value) return { ...form.value, band: '' }
  const input = emptyQso(form.value.stationCallsign)
  for (const field of Object.values(contestCoreFields)) input[field] = form.value[field]
  input.band = ''
  input.callSubject = form.value.callSubject
  input.confirmFrequencyConflict = form.value.confirmFrequencyConflict
  if (
    !entryFields.value.some(({ adifKey }) => adifKey === 'SUBMODE') &&
    form.value.details?.submode
  ) {
    input.details = { submode: form.value.details.submode }
  }
  return input
}

function adoptStackedCall(index: number, call: string) {
  const draft = stackedCalls.value[index]
  if (busy.value || activityUnavailable.value || draft === undefined) return
  form.value.call = call
  adoptedCall.value = { index, call, draft }
}

function clearStackedCalls() {
  if (entryDisabled.value) return
  stackedCalls.value = stackedCalls.value.map(() => '')
  adoptedCall.value = undefined
}

async function save() {
  if (
    busy.value ||
    activityUnavailable.value ||
    !props.instance.permissions.p02Operate ||
    props.instance.blocked
  )
    return
  liveTime.update()
  const draft = createInput()
  errors.value = qsoFormErrors(draft, false, activityMode.value)
  if (errors.value.length) {
    await nextTick()
    errorsElement.value?.focus()
    return
  }
  liveTime.pause()
  saving.value = true
  savedId.value = ''
  const input = {
    ...draft,
    activityId: selectedActivity.value?.id,
    activityVersion: selectedActivity.value?.version,
    [contest.value ? 'contestValues' : 'regularValues']: submittedEntryValues(
      entryFields.value,
      presetValues.value,
      completeRegularForm.value,
    ),
  }
  try {
    const saved = await api.createQso(props.instance.callsignId, {
      ...input,
      requestId: submission.forBody(input),
    })
    savedId.value = saved.qsoId
    savedAuditPending.value = saved.auditPending
    savedReferencePending.value = saved.referencePending
    savedReferenceWarnings.value = saved.referenceWarnings
    const used = adoptedCall.value
    if (used?.call === input.call && stackedCalls.value[used.index] === used.draft) {
      stackedCalls.value[used.index] = ''
    }
    adoptedCall.value = undefined
    submission.reset()
    form.value = emptyQso('')
    extraValues.value = {}
    liveTime.reset()
    initialBody.value = body()
  } catch (error) {
    const failure = writeFailure(error)
    errors.value = [failure.message]
    if (failure.forbidden) emit('access-denied', failure)
    if (failure.status === 409) presetRefreshRequired.value = true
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
  <div class="qsl-min-w-0 qsl-space-y-4">
    <VAlert
      :closable="false"
      v-if="!instance.permissions.p02Operate || instance.blocked"
      type="info"
      title="当前业务无操作权限"
      description="当前账号可以查看通联记录，不能录入日志。"
    />
    <form v-else class="qsl-space-y-4" autocomplete="off" novalidate @submit.prevent="save">
      <QsoEntrySettings
        v-model:edition="edition"
        v-model:stack-enabled="stackEnabled"
        :callsign-id="instance.callsignId"
        :station-callsign="form.stationCallsign"
        :activity-id="selectedActivity?.id"
        :activity-name="selectedActivity?.name || instance.defaultActivity.name"
        :activity-disabled="busy"
        :entry-disabled="entryDisabled"
        :contest="contest"
        :live-following="liveTime.following.value"
        :live-paused="liveTime.paused.value || (liveTime.following.value && hasContactCall)"
        @activity-select="chooseActivity"
        @live-change="liveTime.setFollowing"
        @access-denied="emit('access-denied', $event)"
      />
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
            : '活动已删除，请选择其他活动。'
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
      <VAlert
        v-if="selectedActivity && !entryPreset"
        :closable="false"
        type="warning"
        title="当前活动缺少录入预设"
        description="请前往活动详情设置录入预设，或选择其他活动。"
      />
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
            <VButton
              v-if="presetRefreshRequired && selectedActivity"
              size="sm"
              class="qsl-mt-2"
              :disabled="busy"
              @click="chooseActivity(selectedActivity.id)"
              >重新读取活动</VButton
            >
          </template>
        </VAlert>
      </div>
      <QsoCallStack
        v-if="stackEnabled"
        v-model="stackedCalls"
        :callsign-id="instance.callsignId"
        :disabled="entryDisabled"
        @select="adoptStackedCall"
        @clear="clearStackedCalls"
        @access-denied="emit('access-denied', $event)"
      />
      <QsoFieldsForm
        v-model="form"
        v-model:contest-values="presetValues"
        :edition="contest ? 'contest' : edition"
        :contest-fields="entryPreset?.fields"
        :activity-candidates="selectedActivity?.candidates"
        :disabled="entryDisabled"
        reference-enabled
        new-entry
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
    <VModal
      v-if="pendingDefaults.length"
      title="是否覆盖已有的录入值？"
      :width="720"
      :mount-to-body="true"
      :layer-closable="false"
      @close="pendingDefaults = []"
    >
      <div class="qsl-space-y-3">
        <p class="qsl-mb-3 qsl-text-sm qsl-text-gray-600">
          已切换到“{{
            selectedActivity?.name
          }}”并自动填入空字段。以下内容与新活动默认值不同，请核对是否覆盖；保留已有值也可以继续录入。
        </p>
        <div class="qsl-table-scroll">
          <table class="qsl-data-table">
            <thead>
              <tr>
                <TableSortHeader
                  label="字段"
                  :direction="defaultsOrder.direction('field')"
                  @sort="defaultsOrder.sort('field', $event)"
                />
                <th>当前输入</th>
                <th>活动默认值</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="change in defaultsOrder.rows.value" :key="change.field">
                <td>{{ change.label }}</td>
                <td class="qsl-break-words">{{ defaultValueText(change, change.before) }}</td>
                <td class="qsl-break-words">{{ defaultValueText(change, change.after) }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </div>
      <template #footer>
        <div class="qsl-flex qsl-gap-2">
          <VButton type="secondary" @click="acceptDefaults">覆盖以上字段</VButton>
          <VButton @click="pendingDefaults = []">保留已有值</VButton>
        </div>
      </template>
    </VModal>
  </div>
</template>
