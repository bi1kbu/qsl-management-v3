<script setup lang="ts">
import TableSortHeader from '../components/TableSortHeader.vue'
import { useTableSort } from '../table-order'
import { VAlert, VButton, VModal } from '@halo-dev/components'
import { computed, nextTick, ref, watch } from 'vue'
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
  activityDefaultChanges,
  contestCoreFields,
  contestDefaultChanges,
  isContestCoreField,
  type EntryDefaultChange,
} from '../activity-form-defaults'
import ActivityPicker from '../components/ActivityPicker.vue'
import LiveUtcFieldsSwitch from '../components/LiveUtcFieldsSwitch.vue'
import QsoCallStack from '../components/QsoCallStack.vue'
import QsoFieldsForm from '../components/QsoFieldsForm.vue'
import ReferencePendingNotice from '../components/ReferencePendingNotice.vue'
import RequestState from '../components/RequestState.vue'
import { emptyQso, qsoFormErrors } from '../qso-form'
import { createSubmission } from '../submission'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'
import { useHeaderActivity } from '../use-header-activity'
import { useLiveUtcFields } from '../use-live-utc-fields'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const form = ref(emptyQso(''))
const contestValues = ref<Record<string, string>>({})
const edition = ref<'standard' | 'full'>('standard')
const stackEnabled = ref(false)
const stackedCalls = ref(['', '', '', '', ''])
const adoptedCall = ref<{ index: number; call: string; draft: string }>()
const selectedActivity = ref<Activity>()
const activityMode = computed(() => selectedActivity.value?.mode ?? 'REGULAR')
const contest = computed(() => activityMode.value === 'CONTEST')
const contestPreset = computed(() => (contest.value ? selectedActivity.value?.contestPreset : null))
const presetRefreshRequired = ref(false)
const activityRequest = useScopedRequest<Activity>()
const saving = ref(false)
const liveTime = useLiveUtcFields(
  () => ({ date: form.value.qsoDate, time: form.value.timeOn }),
  (date, time) => Object.assign(form.value, { qsoDate: date, timeOn: time }),
  () => !saving.value && props.instance.permissions.p02Operate && !props.instance.blocked,
)
const body = () => {
  const { date, time } = liveTime.draftFields()
  return JSON.stringify({
    form: { ...form.value, qsoDate: date, timeOn: time },
    contestValues: contestValues.value,
    activityId: selectedActivity.value?.id,
  })
}
const initialBody = ref(body())
const dirty = computed(() => body() !== initialBody.value)
const pendingDefaults = ref<EntryDefaultChange[]>([])
const defaultsOrder = useTableSort(() => pendingDefaults.value, { field: (change) => change.field })
const busy = computed(
  () => saving.value || activityRequest.loading.value || pendingDefaults.value.length > 0,
)
const activityPicker = ref<InstanceType<typeof ActivityPicker>>()
useHeaderActivity(
  computed(() => ({
    label: selectedActivity.value?.name || props.instance.defaultActivity.name,
    disabled: busy.value || !props.instance.permissions.p02Operate || props.instance.blocked,
    onSelect: () => activityPicker.value?.open(),
  })),
)
const activityUnavailable = computed(
  () =>
    Boolean(activityRequest.failure.value) ||
    !selectedActivity.value ||
    selectedActivity.value.deleted ||
    selectedActivity.value.auditPending ||
    (contest.value && (!contestPreset.value || presetRefreshRequired.value)),
)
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
    const changes =
      item.mode === 'CONTEST'
        ? contestDefaultChanges(
            draft,
            contestValues.value,
            props.instance.callsign,
            item,
            item.contestPreset?.fields ?? [],
          )
        : activityDefaultChanges(form.value, props.instance.callsign, item)
    for (const change of changes.empty) applyDefault(change)
    pendingDefaults.value = changes.conflicts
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
  if ('contestDetail' in change) contestValues.value[change.field] = change.after
  else form.value[change.field] = change.after
}

function createInput(): QsoInput {
  if (!contest.value) return form.value
  const input = emptyQso(form.value.stationCallsign)
  for (const field of Object.values(contestCoreFields)) input[field] = form.value[field]
  input.callSubject = form.value.callSubject
  input.confirmFrequencyConflict = form.value.confirmFrequencyConflict
  return input
}

function submittedContestValues() {
  const fields = contestPreset.value?.fields ?? []
  return Object.fromEntries(
    fields
      .filter(({ adifKey }) => !isContestCoreField(adifKey))
      .map(({ adifKey }) => [adifKey, contestValues.value[adifKey] ?? '']),
  )
}

function adoptStackedCall(index: number, call: string) {
  const draft = stackedCalls.value[index]
  if (busy.value || activityUnavailable.value || draft === undefined) return
  form.value.call = call
  adoptedCall.value = { index, call, draft }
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
    ...(contest.value
      ? {
          activityVersion: selectedActivity.value?.version,
          contestValues: submittedContestValues(),
        }
      : {}),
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
    contestValues.value = {}
    liveTime.reset()
    initialBody.value = body()
  } catch (error) {
    const failure = writeFailure(error)
    errors.value = [failure.message]
    if (failure.forbidden) emit('access-denied', failure)
    if (contest.value && failure.status === 409) presetRefreshRequired.value = true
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
      <VAlert
        v-if="contest && !contestPreset"
        :closable="false"
        type="warning"
        title="当前竞赛活动缺少录入预设"
        description="请前往活动详情设置录入预设，或选择其他活动。"
      />
      <ActivityPicker
        ref="activityPicker"
        header-trigger
        :callsign-id="instance.callsignId"
        :selected-id="selectedActivity?.id"
        :selected-name="selectedActivity?.name"
        :disabled="busy"
        @select="chooseActivity"
        @access-denied="emit('access-denied', $event)"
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
              >重新读取竞赛活动</VButton
            >
          </template>
        </VAlert>
      </div>
      <fieldset
        v-if="!contest"
        :disabled="busy || activityUnavailable"
        class="qsl-flex qsl-flex-wrap qsl-gap-4"
      >
        <legend class="qsl-sr-only">录入字段</legend>
        <label class="qsl-inline-flex qsl-items-center qsl-gap-2 qsl-text-sm">
          <input v-model="edition" type="radio" name="qso-edition" value="standard" />
          标准字段
        </label>
        <label class="qsl-inline-flex qsl-items-center qsl-gap-2 qsl-text-sm">
          <input v-model="edition" type="radio" name="qso-edition" value="full" />
          完整字段
        </label>
      </fieldset>
      <LiveUtcFieldsSwitch
        :following="liveTime.following.value"
        :paused="liveTime.paused.value"
        :disabled="busy || activityUnavailable"
        @change="liveTime.setFollowing"
      />
      <label class="qsl-inline-flex qsl-items-center qsl-gap-2 qsl-text-sm">
        <input v-model="stackEnabled" type="checkbox" :disabled="busy || activityUnavailable" />
        堆叠模式
      </label>
      <QsoCallStack
        v-if="stackEnabled"
        v-model="stackedCalls"
        :callsign-id="instance.callsignId"
        :disabled="busy || activityUnavailable"
        @select="adoptStackedCall"
        @access-denied="emit('access-denied', $event)"
      />
      <QsoFieldsForm
        v-model="form"
        v-model:contest-values="contestValues"
        :edition="contest ? 'contest' : edition"
        :contest-fields="contestPreset?.fields"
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
                <td class="qsl-break-words">{{ change.before }}</td>
                <td class="qsl-break-words">{{ change.after }}</td>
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
