<script setup lang="ts">
import { Toast, VAlert, VButton, VCard, VModal } from '@halo-dev/components'
import { computed, onScopeDispose, ref, watch } from 'vue'
import { writeFailure, type CallsignInstance, type RequestFailure } from '../api'
import { eyeballApi, type EyeballActivity } from '../eyeball-api'
import { emptyEyeballActivityDefaults, eyeballDefaultLabels } from '../eyeball-form'
import ClockTimePicker from '../components/ClockTimePicker.vue'
import ListCardHeader from '../components/ListCardHeader.vue'
import RequestState from '../components/RequestState.vue'
import { createSubmission } from '../submission'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const activities = useScopedRequest<EyeballActivity[]>()
const selected = ref<EyeballActivity>()
const formOpen = ref(false)
const name = ref('')
const defaults = ref(emptyEyeballActivityDefaults())
const saving = ref(false)
const retrying = ref('')
const failure = ref('')
const stale = ref(false)
const submission = createSubmission()
const busy = computed(() => saving.value || !!retrying.value)
const canEdit = computed(() => props.instance.permissions.p03Operate && !props.instance.blocked)
const body = computed(() => ({ name: name.value, defaults: defaults.value }))
const baseline = ref('')
const dirty = computed(() => formOpen.value && JSON.stringify(body.value) !== baseline.value)
useUnsavedForm(dirty, busy)

let revision = 0
onScopeDispose(() => revision++)
const load = () => activities.run(() => eyeballApi.activities(props.instance.callsignId))
watch(
  () => props.instance.callsignId,
  () => {
    revision++
    formOpen.value = false
    saving.value = false
    retrying.value = ''
    failure.value = ''
    submission.reset()
    void load()
  },
  { immediate: true },
)
watch(activities.failure, (value) => {
  if (value?.forbidden) emit('access-denied', value)
})

function open(activity?: EyeballActivity) {
  if (!canEdit.value || busy.value || activity?.builtIn || activity?.auditPending) return
  selected.value = activity
  name.value = activity?.name ?? ''
  defaults.value = activity ? { ...activity.defaults } : emptyEyeballActivityDefaults()
  baseline.value = JSON.stringify(body.value)
  failure.value = ''
  stale.value = false
  submission.reset()
  formOpen.value = true
}

function close() {
  if (busy.value) return
  if (stale.value) void load()
  failure.value = ''
  formOpen.value = false
}

function showFailure(error: unknown) {
  const result = writeFailure(error)
  failure.value = result.message
  if (result.forbidden) emit('access-denied', result)
  return result
}

async function save() {
  if (!canEdit.value || busy.value || stale.value) return
  if (!name.value.trim()) {
    failure.value = '请填写换卡活动名称。'
    return
  }
  const activity = selected.value
  const current = revision
  const callsignId = props.instance.callsignId
  const input = { name: name.value, defaults: { ...defaults.value } }
  saving.value = true
  failure.value = ''
  try {
    if (activity && activity.version !== null) {
      await eyeballApi.updateActivity(callsignId, activity.id, {
        ...input,
        version: activity.version,
      })
    } else {
      await eyeballApi.createActivity(callsignId, {
        ...input,
        requestId: submission.forBody(input),
      })
    }
    if (current !== revision) return
    formOpen.value = false
    Toast.success('换卡活动已保存。')
    await load()
  } catch (error) {
    if (current !== revision) return
    const result = showFailure(error)
    stale.value =
      !!activity && (result.status === 409 || result.status === undefined || result.status >= 500)
  } finally {
    if (current === revision) saving.value = false
  }
}

async function retryAudit(activity: EyeballActivity) {
  if (busy.value || !props.instance.permissions.p03AuditRecovery) return
  const current = revision
  retrying.value = activity.id
  failure.value = ''
  try {
    await eyeballApi.retryActivityAudit(props.instance.callsignId, activity.id)
    if (current !== revision) return
    Toast.success('审计已补记。')
    await load()
  } catch (error) {
    if (current === revision) showFailure(error)
  } finally {
    if (current === revision) retrying.value = ''
  }
}
</script>

<template>
  <VCard>
    <template #header>
      <ListCardHeader :title="`${instance.callsign} · 换卡活动`">
        <VButton
          v-if="canEdit"
          type="secondary"
          :disabled="busy || !activities.data.value"
          @click="open()"
          >新建活动</VButton
        >
      </ListCardHeader>
    </template>
    <RequestState
      :loading="activities.loading.value"
      :failure="activities.failure.value"
      @retry="load"
    />
    <VAlert v-if="failure && !formOpen" type="error" :closable="false" :description="failure" />
    <div v-if="activities.data.value" class="qsl-table-scroll">
      <table class="qsl-data-table qsl-min-w-[780px]">
        <thead>
          <tr>
            <th>活动名称</th>
            <th>默认日期和时间（UTC）</th>
            <th>我方 QTH（中文）</th>
            <th>我方 QTH（英文）</th>
            <th>默认卡面留言</th>
            <th v-if="canEdit || instance.permissions.p03AuditRecovery">操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="activity in activities.data.value" :key="activity.id">
            <td class="qsl-break-words">
              {{ activity.name }}
              <p v-if="activity.builtIn" class="qsl-text-gray-500">内置活动</p>
              <p v-if="activity.auditPending" class="qsl-text-amber-700">审计待补记</p>
            </td>
            <td>
              {{
                [activity.defaults.exchangeDate, activity.defaults.exchangeTime]
                  .filter(Boolean)
                  .join(' ') || '—'
              }}
            </td>
            <td class="qsl-break-words">{{ activity.defaults.myCity || '—' }}</td>
            <td class="qsl-break-words">{{ activity.defaults.myCityIntl || '—' }}</td>
            <td class="qsl-whitespace-pre-wrap qsl-break-words">
              {{ activity.defaults.message || '—' }}
            </td>
            <td v-if="canEdit || instance.permissions.p03AuditRecovery">
              <VButton
                v-if="activity.auditPending && instance.permissions.p03AuditRecovery"
                :loading="retrying === activity.id"
                :disabled="busy"
                @click="retryAudit(activity)"
                >补记审计</VButton
              >
              <VButton
                v-else-if="canEdit && !activity.builtIn"
                :disabled="busy || activity.auditPending"
                @click="open(activity)"
                >编辑</VButton
              >
            </td>
          </tr>
        </tbody>
      </table>
    </div>
    <VModal
      v-if="formOpen"
      :title="selected ? '编辑换卡活动' : '新建换卡活动'"
      :mount-to-body="true"
      :layer-closable="false"
      @close="close"
    >
      <form class="qsl-space-y-3" novalidate @submit.prevent="save">
        <VAlert v-if="failure" type="error" :closable="false" :description="failure" />
        <FormKit
          v-model="name"
          type="text"
          label="活动名称 *"
          maxlength="500"
          :disabled="busy || stale"
          :delay="0"
        />
        <p class="qsl-text-sm qsl-text-gray-600">
          下列预设均可留空。日期和时间为固定值，每次登记时仍可调整。
        </p>
        <FormKit
          v-model="defaults.exchangeDate"
          type="date"
          :label="eyeballDefaultLabels.exchangeDate"
          :disabled="busy || stale"
          :delay="0"
        />
        <ClockTimePicker
          v-model="defaults.exchangeTime"
          :label="eyeballDefaultLabels.exchangeTime"
          :disabled="busy || stale"
        />
        <FormKit
          v-model="defaults.myCity"
          type="text"
          :label="eyeballDefaultLabels.myCity"
          maxlength="500"
          :disabled="busy || stale"
          :delay="0"
        />
        <FormKit
          v-model="defaults.myCityIntl"
          type="text"
          :label="eyeballDefaultLabels.myCityIntl"
          maxlength="500"
          :disabled="busy || stale"
          :delay="0"
        />
        <FormKit
          v-model="defaults.message"
          type="textarea"
          :label="eyeballDefaultLabels.message"
          maxlength="2000"
          :disabled="busy || stale"
          :delay="0"
        />
      </form>
      <template #footer>
        <div class="qsl-flex qsl-gap-2">
          <VButton :disabled="busy" @click="close">{{ stale ? '关闭并刷新' : '取消' }}</VButton>
          <VButton
            type="secondary"
            :disabled="!dirty || !canEdit || busy || stale"
            :loading="saving"
            @click="save"
            >保存活动</VButton
          >
        </div>
      </template>
    </VModal>
  </VCard>
</template>
