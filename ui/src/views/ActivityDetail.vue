<script setup lang="ts">
import { Dialog, Toast, VAlert, VButton, VCard } from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { activityApi, type Activity, type ActivityInput } from '../activity-api'
import type { CallsignInstance, RequestFailure } from '../api'
import { verifiedAtUtc } from '../reference-form'
import { writeFailure } from '../request-failure'
import { createSubmission } from '../submission'
import { displayInstant, displayTimeText } from '../time-display'
import { useReferenceDetail } from '../use-reference-detail'
import { useTimeDisplay } from '../use-time-display'
import { useUnsavedForm } from '../use-unsaved-form'
import AuditPendingNotice from '../components/AuditPendingNotice.vue'
import RequestState from '../components/RequestState.vue'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const router = useRouter()
const creating = computed(() => route.name === 'QslActivityCreate')
const id = computed(() => String(route.params.activityId || ''))
const detail = useReferenceDetail(() => activityApi.get(props.instance.callsignId, id.value))
const { timeZone } = useTimeDisplay()
const saving = ref(false)
const busy = computed(() => saving.value || detail.busy.value)
const error = ref('')
const submission = createSubmission()
const canEdit = computed(() => props.instance.permissions.p02Operate && !props.instance.blocked)
const disabled = computed(
  () =>
    busy.value ||
    !canEdit.value ||
    (!creating.value &&
      (!detail.data.value || detail.data.value.deleted || detail.data.value.auditPending)),
)

function empty(): ActivityInput {
  return {
    name: '',
    description: '',
    startsAt: '',
    endsAt: '',
    callsignSuffix: '',
    template: { myRig: '', myAntenna: '', myFeedline: '', txPwr: '', myCity: '', myGridsquare: '' },
  }
}
const form = ref(empty())
const baseline = ref(JSON.stringify(form.value))
const dirty = computed(() => JSON.stringify(form.value) !== baseline.value)
useUnsavedForm(dirty, busy)

function resetForm(item?: Activity) {
  form.value = item
    ? {
        name: item.name,
        description: item.description || '',
        startsAt: item.startsAt?.replace(/Z$/, '') || '',
        endsAt: item.endsAt?.replace(/Z$/, '') || '',
        callsignSuffix: item.callsignSuffix || '',
        template: {
          myRig: item.template?.myRig || '',
          myAntenna: item.template?.myAntenna || '',
          myFeedline: item.template?.myFeedline || '',
          txPwr: item.template?.txPwr || '',
          myCity: item.template?.myCity || '',
          myGridsquare: item.template?.myGridsquare || '',
        },
      }
    : empty()
  baseline.value = JSON.stringify(form.value)
}
async function load() {
  if (creating.value) return
  const item = await detail.load()
  if (item && !dirty.value) resetForm(item)
}
watch(
  [creating, id],
  async () => {
    detail.clear()
    detail.error.value = ''
    error.value = ''
    submission.reset()
    resetForm()
    await load()
  },
  { immediate: true },
)
watch(detail.failure, (value) => {
  if (value?.forbidden) emit('access-denied', value)
})

function utcTime(value: string | null, label: string) {
  try {
    return verifiedAtUtc(value || '')
  } catch (cause) {
    throw new Error(
      cause instanceof Error ? cause.message.replace(/核实时间/g, label) : `${label}无效。`,
    )
  }
}
async function save() {
  if (disabled.value) return
  error.value = ''
  if (!form.value.name.trim()) {
    error.value = '请填写活动名称。'
    return
  }
  let startsAt: string | null
  let endsAt: string | null
  try {
    startsAt = utcTime(form.value.startsAt, '开始时间')
    endsAt = utcTime(form.value.endsAt, '结束时间')
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '活动时间无效。'
    return
  }
  const template = {
    myRig: form.value.template.myRig || null,
    myAntenna: form.value.template.myAntenna || null,
    myFeedline: form.value.template.myFeedline || null,
    txPwr: form.value.template.txPwr || null,
    myCity: form.value.template.myCity || null,
    myGridsquare: form.value.template.myGridsquare || null,
  }
  const input: ActivityInput = {
    ...form.value,
    description: form.value.description || null,
    startsAt,
    endsAt,
    callsignSuffix: form.value.callsignSuffix || null,
    template,
  }
  if (!creating.value) {
    const item = detail.data.value
    if (
      item &&
      (await detail.perform(() =>
        activityApi.update(props.instance.callsignId, item.id, { ...input, version: item.version }),
      ))
    )
      resetForm(detail.data.value)
    return
  }
  saving.value = true
  try {
    const item = await activityApi.create(props.instance.callsignId, {
      ...input,
      requestId: submission.forBody(input),
    })
    resetForm(item)
    submission.reset()
    Toast.success(item.auditPending ? '活动已保存，审计待补记。' : '活动已保存。')
    saving.value = false
    await router.replace({
      name: 'QslActivityDetail',
      params: { activityId: item.id },
      query: { callsignId: props.instance.callsignId },
    })
  } catch (cause) {
    const failure = writeFailure(cause)
    error.value = failure.message
    if (failure.forbidden) emit('access-denied', failure)
  } finally {
    saving.value = false
  }
}
function state() {
  const item = detail.data.value
  if (
    !item ||
    item.defaultActivity ||
    !props.instance.permissions.p02Manage ||
    props.instance.blocked ||
    busy.value ||
    dirty.value ||
    item.auditPending
  )
    return
  Dialog.warning({
    title: item.deleted ? '恢复活动？' : '软删除活动？',
    description: `${item.name}：${item.deleted ? '恢复后可供本实例的新日志选择，原ID和台站模板保留。' : '退出新日志活动选择；已有QSO、卡片及其快照保持不变。'}`,
    confirmText: item.deleted ? '恢复活动' : '软删除',
    cancelText: '取消',
    showCancel: true,
    onConfirm: () =>
      detail.perform(() =>
        activityApi.state(props.instance.callsignId, item.id, item.version, !item.deleted),
      ),
  })
}
</script>

<template>
  <div class="qsl-max-w-5xl qsl-space-y-4">
    <p class="qsl-text-xs qsl-text-gray-500">
      {{ instance.callsign }} ·
      每个活动一套台站模板；选择活动后自动填入新日志的空字段，覆盖已有不同值前须确认。实际完整呼号和其他实际值仍可手工更正。
    </p>
    <RequestState :loading="detail.loading.value" :failure="detail.failure.value" @retry="load" />
    <VAlert v-if="error" :closable="false" type="error" title="保存未完成" :description="error" />
    <VAlert
      v-if="detail.error.value"
      :closable="false"
      type="error"
      title="请核对处理结果"
      :description="detail.error.value"
      ><template #actions
        ><VButton :disabled="busy" @click="detail.refresh">重新读取并核对</VButton></template
      ></VAlert
    >
    <VAlert
      v-if="!canEdit"
      :closable="false"
      type="info"
      title="当前活动仅可查看"
      description="新增及维护活动需要本实例P02操作权限；软删除和恢复需要P02管理权限。"
    />
    <template v-if="creating || detail.data.value">
      <AuditPendingNotice
        v-if="detail.data.value"
        :pending="detail.data.value.auditPending"
        :retrying="busy"
        :can-retry="instance.permissions.p02AuditRecovery && !busy"
        @retry="detail.perform(() => activityApi.retryAudit(instance.callsignId, id))"
      />
      <VCard :title="creating ? '新建活动' : detail.data.value?.name">
        <div v-if="detail.data.value" class="qsl-mb-4 qsl-space-y-2 qsl-text-xs qsl-text-gray-500">
          <p>
            {{ detail.data.value.defaultActivity ? '默认活动 · 不可软删除' : '普通活动'
            }}{{ detail.data.value.deleted ? ' · 已软删除' : '' }}
          </p>
          <p>
            创建人：{{ detail.data.value.createdBy }} ·
            {{ displayTimeText(displayInstant(detail.data.value.createdAt, timeZone)) }}
          </p>
          <p>
            更新人：{{ detail.data.value.updatedBy }} ·
            {{ displayTimeText(displayInstant(detail.data.value.updatedAt, timeZone)) }}
          </p>
          <p v-if="detail.data.value.startsAt">
            开始时间：{{ displayTimeText(displayInstant(detail.data.value.startsAt, timeZone)) }}
          </p>
          <p v-if="detail.data.value.endsAt">
            结束时间：{{ displayTimeText(displayInstant(detail.data.value.endsAt, timeZone)) }}
          </p>
        </div>
        <form class="qsl-space-y-4" @submit.prevent="save">
          <fieldset :disabled="disabled" class="qsl-space-y-4">
            <FormKit
              outer-class="!qsl-py-0"
              v-model="form.name"
              type="text"
              label="活动名称 *"
              required
              :delay="0"
            />
            <FormKit
              outer-class="!qsl-py-0"
              v-model="form.description"
              type="textarea"
              label="活动说明"
              :delay="0"
            />
            <div class="qsl-grid qsl-gap-4 sm:qsl-grid-cols-2">
              <FormKit
                outer-class="!qsl-py-0"
                v-model="form.startsAt"
                type="text"
                label="开始时间（UTC）"
                help="选填：YYYY-MM-DDTHH:mm，可附秒及最多9位小数，或粘贴UTC ISO时间。"
                :delay="0"
              />
              <FormKit
                outer-class="!qsl-py-0"
                v-model="form.endsAt"
                type="text"
                label="结束时间（UTC）"
                help="选填；未知时间留空，不会根据当前时间补造。"
                :delay="0"
              />
            </div>
            <FormKit
              outer-class="!qsl-py-0"
              v-model="form.callsignSuffix"
              type="text"
              list="qsl-activity-suffix-options"
              label="我方呼号后缀"
              help="可选择P、M、MM、AM、QRP，也可填写其他或多段后缀，如P/QRP；不含主呼号，留空表示无后缀。"
              :delay="0"
            />
            <datalist id="qsl-activity-suffix-options">
              <option
                v-for="suffix in ['P', 'M', 'MM', 'AM', 'QRP']"
                :key="suffix"
                :value="suffix"
              />
            </datalist>
            <h3 class="qsl-text-sm qsl-font-medium">台站录入模板</h3>
            <p class="qsl-text-xs qsl-text-gray-500">
              仅填写已知资料；留空字段不会清除日志中已填的实际值，不影响既有QSO和卡片。
            </p>
            <div class="qsl-grid qsl-gap-4 sm:qsl-grid-cols-2">
              <FormKit
                outer-class="!qsl-py-0"
                v-model="form.template.myRig"
                type="text"
                label="我方设备"
                :delay="0"
              />
              <FormKit
                outer-class="!qsl-py-0"
                v-model="form.template.myAntenna"
                type="text"
                label="我方天线"
                :delay="0"
              />
              <FormKit
                outer-class="!qsl-py-0"
                v-model="form.template.myFeedline"
                type="text"
                label="我方馈线"
                :delay="0"
              />
              <FormKit
                outer-class="!qsl-py-0"
                v-model="form.template.txPwr"
                type="text"
                inputmode="decimal"
                label="我方发射功率（W）"
                :delay="0"
              />
              <FormKit
                outer-class="!qsl-py-0"
                v-model="form.template.myCity"
                type="text"
                label="我方通联地点（城市）"
                :delay="0"
              />
              <FormKit
                outer-class="!qsl-py-0"
                v-model="form.template.myGridsquare"
                type="text"
                label="我方网格"
                :delay="0"
              />
            </div>
            <VButton
              v-if="canEdit"
              type="secondary"
              :disabled="disabled || !dirty"
              :loading="busy"
              @click="save"
              >保存活动与模板</VButton
            >
          </fieldset>
        </form>
        <VButton
          v-if="
            detail.data.value &&
            !detail.data.value.defaultActivity &&
            instance.permissions.p02Manage &&
            !instance.blocked
          "
          class="qsl-mt-4"
          :disabled="busy || dirty || detail.data.value.auditPending"
          @click="state"
          >{{ detail.data.value.deleted ? '人工恢复活动' : '软删除活动' }}</VButton
        >
      </VCard>
    </template>
    <VButton
      :disabled="busy"
      :route="{ name: 'QslActivities', query: { callsignId: instance.callsignId } }"
      >返回活动管理</VButton
    >
  </div>
</template>
