<script setup lang="ts">
import { Dialog, Toast, VAlert, VButton, VCard } from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import { writeFailure, type CallsignInstance, type RequestFailure } from '../api'
import {
  paperMailApi,
  paperMailPolicyOptions,
  paperMailSceneLabels,
  paperMailStateLabels,
  type PaperMailSettings,
  type PaperMailScene,
  type PaperMailNotice,
  type PaperMailPreview,
} from '../paper-mail-api'
import { createSubmission } from '../submission'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'
import PaperMailPanel from '../components/PaperMailPanel.vue'
import RequestState from '../components/RequestState.vue'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const settings = useScopedRequest<PaperMailSettings>()
const preview = useScopedRequest<PaperMailPreview>()
const draft = ref<Pick<PaperMailSettings, 'produced' | 'dispatched' | 'received'>>({
  produced: 'MANUAL',
  dispatched: 'MANUAL',
  received: 'MANUAL',
})
const canOperate = computed(() => props.instance.permissions.p03Operate && !props.instance.blocked)
const busy = ref(false)
const error = ref('')
const needsReload = ref(false)
const refreshToken = ref(0)
const baseline = ref(JSON.stringify(draft.value))
const dirty = computed(() => JSON.stringify(draft.value) !== baseline.value)
const testEmail = ref('')
const testScene = ref<PaperMailScene>('PRODUCED')
const testResult = ref<PaperMailNotice>()
const testUncertain = ref(false)
const testSubmission = createSubmission()
useUnsavedForm(dirty, busy)
function accept(value: PaperMailSettings) {
  settings.data.value = value
  draft.value = { produced: value.produced, dispatched: value.dispatched, received: value.received }
  baseline.value = JSON.stringify(draft.value)
  needsReload.value = false
}
async function load() {
  if (!canOperate.value) return settings.clear()
  const value = await settings.run(() => paperMailApi.settings(props.instance.callsignId))
  if (value) accept(value)
}
watch(
  () => props.instance.callsignId,
  () => {
    error.value = ''
    testEmail.value = props.instance.profile.email ?? ''
    testScene.value = 'PRODUCED'
    testResult.value = undefined
    testUncertain.value = false
    testSubmission.reset()
    settings.clear()
    void load()
  },
  { immediate: true },
)
watch([settings.failure, preview.failure], (failures) => {
  for (const failure of failures) if (failure?.forbidden) emit('access-denied', failure)
})
function loadPreview() {
  if (!canOperate.value) return preview.clear()
  return preview.run(() => paperMailApi.preview(props.instance.callsignId, testScene.value))
}
watch([() => props.instance.callsignId, testScene], loadPreview, { immediate: true })
watch([testEmail, testScene], () => {
  testResult.value = undefined
  testUncertain.value = false
})
async function execute(action: () => Promise<void>) {
  if (busy.value) return
  const scope = props.instance.callsignId
  busy.value = true
  error.value = ''
  try {
    await action()
  } catch (cause) {
    const failure = writeFailure(cause)
    if (scope === props.instance.callsignId) {
      error.value = failure.message
      if (failure.forbidden) emit('access-denied', failure)
    }
  } finally {
    busy.value = false
  }
}
function reload() {
  if (busy.value) return
  if (dirty.value)
    Dialog.warning({
      title: '重新读取邮件策略？',
      description: '未保存的策略调整将被当前设置替换。',
      confirmText: '重新读取',
      cancelText: '保留输入',
      showCancel: true,
      onConfirm: load,
    })
  else void load()
}
async function save() {
  const value = settings.data.value
  if (!value || !props.instance.permissions.p03Manage || needsReload.value || value.auditPending)
    return
  const scope = props.instance.callsignId
  const input = { version: value.version, ...draft.value }
  await execute(async () => {
    try {
      const result = await paperMailApi.saveSettings(scope, input)
      if (scope === props.instance.callsignId) {
        accept(result)
        Toast.success('纸卡邮件策略已保存。')
      }
    } catch (cause) {
      if (scope === props.instance.callsignId) needsReload.value = true
      throw cause
    }
  })
}
function retrySettingsAudit() {
  const scope = props.instance.callsignId
  return execute(async () => {
    const result = await paperMailApi.retrySettingsAudit(scope)
    if (scope === props.instance.callsignId) accept(result)
  })
}
function sendTest() {
  if (
    !canOperate.value ||
    busy.value ||
    !testEmail.value.trim() ||
    testResult.value ||
    testUncertain.value
  )
    return
  const input = { scene: testScene.value, email: testEmail.value.trim() }
  const scope = props.instance.callsignId
  Dialog.warning({
    title: '发送纸卡测试邮件？',
    description: `将向 ${input.email} 发送一封${paperMailSceneLabels[input.scene]}测试邮件，不改变真实卡片或包裹状态。失败和结果未知均不重发。`,
    confirmText: '发送测试邮件',
    cancelText: '取消',
    showCancel: true,
    onConfirm: () => {
      if (scope !== props.instance.callsignId) return
      return execute(async () => {
        try {
          const result = await paperMailApi.test(scope, {
            ...input,
            requestId: testSubmission.forBody(input),
          })
          if (scope === props.instance.callsignId) testResult.value = result
        } catch (cause) {
          const failure = writeFailure(cause)
          if (scope === props.instance.callsignId)
            testUncertain.value = failure.status === undefined || failure.status >= 500
          throw cause
        } finally {
          if (scope === props.instance.callsignId) refreshToken.value++
        }
      })
    },
  })
}
</script>

<template>
  <div class="qsl-space-y-4">
    <VAlert
      v-if="!canOperate"
      type="info"
      :closable="false"
      title="当前没有纸卡邮件操作权限"
      description="邮件地址和正文仅向本呼号的卡片业务操作员及管理者开放。"
    />
    <template v-else>
      <VAlert
        v-if="error"
        type="error"
        :closable="false"
        title="请核对邮件操作结果"
        :description="error"
      />
      <VCard :title="`${instance.callsign} · 纸卡邮件策略`">
        <RequestState
          :loading="settings.loading.value"
          :failure="settings.failure.value"
          @retry="reload"
        />
        <p class="qsl-mb-4 qsl-text-sm qsl-text-gray-600">
          制卡完成和本站收卡回执适用于 QSL
          与线上眼球卡。投递提醒按确认组组织，同组多张卡合为一封。自动发送受团队总开关控制，设置变化不补发历史通知。
        </p>
        <template v-if="settings.data.value">
          <VAlert
            v-if="needsReload"
            type="warning"
            :closable="false"
            title="请重新读取策略后再保存"
          />
          <VAlert
            v-if="settings.data.value.auditPending"
            type="warning"
            :closable="false"
            title="邮件策略审计待补记"
          />
          <fieldset
            :disabled="
              busy ||
              needsReload ||
              !instance.permissions.p03Manage ||
              settings.data.value.auditPending
            "
          >
            <div class="qsl-grid qsl-gap-4 md:qsl-grid-cols-3">
              <FormKit
                v-model="draft.produced"
                type="select"
                label="制卡完成通知"
                :options="paperMailPolicyOptions"
                :delay="0"
              />
              <FormKit
                v-model="draft.dispatched"
                type="select"
                label="投递提醒"
                :options="paperMailPolicyOptions"
                :delay="0"
              />
              <FormKit
                v-model="draft.received"
                type="select"
                label="本站收卡回执"
                :options="paperMailPolicyOptions"
                :delay="0"
              />
            </div>
          </fieldset>
          <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
            <VButton
              v-if="instance.permissions.p03Manage"
              type="secondary"
              :disabled="busy || !dirty || needsReload || settings.data.value.auditPending"
              @click="save"
              >保存策略</VButton
            >
            <VButton :disabled="busy" @click="reload">重新读取</VButton>
            <VButton
              v-if="instance.permissions.p03Manage && settings.data.value.auditPending"
              :disabled="busy"
              @click="retrySettingsAudit"
              >补记策略审计</VButton
            >
          </div>
        </template>
      </VCard>
      <PaperMailPanel
        :callsign-id="instance.callsignId"
        :refresh-token="refreshToken"
        :disabled="busy"
        @access-denied="emit('access-denied', $event)"
      />
      <VCard title="测试纸卡邮件">
        <p class="qsl-mb-3 qsl-text-sm qsl-text-gray-600">
          使用相应场景的默认模板发送一封样例邮件。请明确填写测试邮箱，测试结果同样保存在邮件记录中。
        </p>
        <div class="qsl-grid qsl-gap-4 md:qsl-grid-cols-2">
          <FormKit
            v-model="testScene"
            type="select"
            label="测试场景"
            :options="
              Object.entries(paperMailSceneLabels).map(([value, label]) => ({ value, label }))
            "
            :disabled="busy"
            :delay="0"
          />
          <FormKit
            v-model="testEmail"
            type="email"
            label="测试收件邮箱"
            :disabled="busy"
            maxlength="320"
            :delay="0"
          />
        </div>
        <RequestState
          :loading="preview.loading.value"
          :failure="preview.failure.value"
          @retry="loadPreview"
        />
        <details v-if="preview.data.value" class="qsl-mb-4 qsl-text-sm">
          <summary class="qsl-cursor-pointer">预览默认邮件模板（样例内容）</summary>
          <div class="qsl-space-y-3 qsl-py-3">
            <p class="qsl-font-semibold">{{ preview.data.value.subject }}</p>
            <p class="qsl-whitespace-pre-wrap qsl-break-words">{{ preview.data.value.body }}</p>
          </div>
        </details>
        <VAlert
          v-if="testUncertain"
          type="warning"
          :closable="false"
          title="本次测试请求结果待核对"
          description="请刷新邮件记录查看，不重复提交此次测试。"
        />
        <p v-if="testResult" class="qsl-mb-3 qsl-text-sm" role="status">
          {{ paperMailStateLabels[testResult.state]
          }}{{ testResult.failure ? `：${testResult.failure}` : '' }}
        </p>
        <VButton
          :disabled="busy || !testEmail.trim() || !!testResult || testUncertain"
          @click="sendTest"
          >发送测试邮件</VButton
        >
      </VCard>
    </template>
  </div>
</template>
