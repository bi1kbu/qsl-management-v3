<script setup lang="ts">
import { Dialog, VAlert, VButton, VCard } from '@halo-dev/components'
import { computed, onMounted, ref, shallowRef, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { writeFailure, type CallsignInstance, type Qso, type RequestFailure } from '../api'
import {
  eqslMailTemplateApi,
  type EqslMailTemplate,
  type EqslMailTemplateInput,
  type EqslMailPreview,
} from '../eqsl-mail-template-api'
import { eqslTemplateApi, type EqslTemplateOptions } from '../eqsl-template-api'
import EqslTemplateQsoPicker from '../components/EqslTemplateQsoPicker.vue'
import EqslTemplateJsonEditor from '../components/EqslTemplateJsonEditor.vue'
import RequestState from '../components/RequestState.vue'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'
import { useEqslTemplateJson } from '../use-eqsl-template-json'
import { createSubmission } from '../submission'
import { commandMustKeepOriginal } from '../received-card-api'
import { displayQsoTime, displayTimeText } from '../time-display'
import { useTimeDisplay } from '../use-time-display'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const router = useRouter()
const { timeZone } = useTimeDisplay()
const templateId = computed(() =>
  typeof route.params.templateId === 'string' ? route.params.templateId : '',
)
const record = useScopedRequest<EqslMailTemplate>()
const options = useScopedRequest<EqslTemplateOptions>()
const preview = useScopedRequest<EqslMailPreview>()
const form = ref({ name: '', enabled: true, subject: '', body: '' })
const json = useEqslTemplateJson<EqslMailTemplateInput>(() => form.value)
const baseline = ref(JSON.stringify(form.value))
const selectedVariable = ref('')
const variableTarget = ref('subject')
const selectedQso = ref<Qso>()
const qsoPickerVisible = ref(false)
const saving = ref(false)
const busy = computed(() => saving.value || json.busy.value)
const error = ref('')
const success = ref('')
const pendingCreate = shallowRef<Parameters<typeof eqslMailTemplateApi.create>[1]>()
const uncertainCreate = ref(false)
const submission = createSubmission()
const canRead = computed(
  () =>
    props.instance.permissions.p03Operate ||
    props.instance.permissions.p03Manage ||
    props.instance.permissions.canContinueCards ||
    props.instance.permissions.canManageExistingCards,
)
const canLoadOptions = computed(
  () =>
    !props.instance.blocked &&
    (props.instance.permissions.p03Operate || props.instance.permissions.p03Manage),
)
const canManage = computed(() => props.instance.permissions.p03Manage && !props.instance.blocked)
const ready = computed(() =>
  Boolean(
    (options.data.value || (templateId.value && !canLoadOptions.value)) &&
    (!templateId.value || record.data.value),
  ),
)
const canPreview = computed(
  () =>
    canLoadOptions.value &&
    Boolean(options.data.value?.canPreview) &&
    (form.value.enabled || canManage.value),
)
const dirty = computed(
  () =>
    Boolean(pendingCreate.value) ||
    json.dirty.value ||
    baseline.value !== JSON.stringify(form.value),
)
const readOnly = computed(
  () =>
    !canManage.value ||
    busy.value ||
    Boolean(record.data.value?.auditPending) ||
    Boolean(pendingCreate.value),
)
const saveDisabled = computed(
  () =>
    !canManage.value ||
    !ready.value ||
    busy.value ||
    Boolean(record.data.value?.auditPending) ||
    json.dirty.value ||
    !dirty.value,
)
useUnsavedForm(dirty, busy)
const variableOptions = computed(() => [
  { value: '', label: '选择通联变量' },
  ...(options.data.value?.fields.map((field) => ({
    value: field.id,
    label: `${field.label}${field.unit ? `（${field.unit}）` : ''}`,
  })) || []),
])

function accept(value: EqslMailTemplate) {
  record.data.value = value
  form.value = {
    name: value.name,
    enabled: value.enabled,
    subject: value.subject,
    body: value.body,
  }
  baseline.value = JSON.stringify(form.value)
  json.reset()
}
async function confirmJson() {
  if (readOnly.value || !json.dirty.value) return
  const value = await json.validate((text) =>
    eqslMailTemplateApi.validateJson(props.instance.callsignId, text),
  )
  if (value && canManage.value) {
    form.value = value
    json.accept()
  }
}
async function load() {
  if (!canRead.value) return
  const [, value] = await Promise.all([
    canLoadOptions.value
      ? options.run(() => eqslTemplateApi.options(props.instance.callsignId))
      : options.clear(),
    templateId.value
      ? record.run(() => eqslMailTemplateApi.get(props.instance.callsignId, templateId.value))
      : Promise.resolve(undefined),
  ])
  if (value) accept(value)
}
onMounted(load)
watch([record.failure, options.failure, preview.failure, json.failure], (failures) => {
  for (const failure of failures) if (failure?.forbidden) emit('access-denied', failure)
})
watch(
  [form, selectedQso, canPreview, () => props.instance.callsignId],
  () => {
    preview.clear()
    success.value = ''
  },
  { deep: true, flush: 'sync' },
)
watch(
  [canPreview, () => props.instance.callsignId],
  () => {
    selectedQso.value = undefined
    qsoPickerVisible.value = false
  },
  { flush: 'sync' },
)

function appendVariable() {
  if (readOnly.value || !selectedVariable.value) return
  const variable = `{{${selectedVariable.value}}}`
  if (variableTarget.value === 'subject') form.value.subject += variable
  else form.value.body += variable
}
function chooseQso(qso: Qso) {
  selectedQso.value = qso
  qsoPickerVisible.value = false
}
async function renderPreview() {
  if (!canPreview.value || !selectedQso.value || preview.loading.value) return
  await preview.run(() =>
    eqslMailTemplateApi.preview(props.instance.callsignId, {
      qsoId: selectedQso.value!.qsoId,
      subject: form.value.subject,
      body: form.value.body,
    }),
  )
}
async function save() {
  if (saveDisabled.value) return
  saving.value = true
  error.value = ''
  success.value = ''
  try {
    const current = record.data.value
    let value: EqslMailTemplate
    if (current)
      value = await eqslMailTemplateApi.update(props.instance.callsignId, current.id, {
        ...form.value,
        version: current.version,
        businessRevision: current.businessRevision,
      })
    else {
      if (!pendingCreate.value)
        pendingCreate.value = { ...form.value, requestId: submission.forBody(form.value) }
      value = await eqslMailTemplateApi.create(props.instance.callsignId, pendingCreate.value)
    }
    accept(value)
    pendingCreate.value = undefined
    uncertainCreate.value = false
    success.value = value.auditPending ? '邮件模板已保存，审计待补记。' : '邮件模板已保存。'
    if (!templateId.value) {
      saving.value = false
      await router.replace({
        name: 'QslEqslMailTemplateEdit',
        params: { templateId: value.id },
        query: { callsignId: props.instance.callsignId },
      })
    }
  } catch (cause) {
    const failure = writeFailure(cause)
    if (pendingCreate.value) {
      uncertainCreate.value = commandMustKeepOriginal(uncertainCreate.value, failure.status)
      if (!uncertainCreate.value) {
        pendingCreate.value = undefined
        submission.reset()
      }
    }
    error.value = failure.message
    if (failure.forbidden) {
      if (options.data.value) options.data.value = { ...options.data.value, canPreview: false }
      if (!uncertainCreate.value) emit('access-denied', failure)
    }
  } finally {
    saving.value = false
  }
}
async function retryAudit() {
  if (!record.data.value || !canManage.value || busy.value) return
  saving.value = true
  error.value = ''
  try {
    accept(await eqslMailTemplateApi.retryAudit(props.instance.callsignId, record.data.value.id))
  } catch (cause) {
    const failure = writeFailure(cause)
    error.value = failure.message
    if (failure.forbidden) emit('access-denied', failure)
  } finally {
    saving.value = false
  }
}
function reload() {
  if (busy.value || pendingCreate.value) return
  if (!dirty.value) {
    void load()
    return
  }
  Dialog.warning({
    title: '放弃修改并重新读取？',
    description: '尚未保存的邮件文字将被已保存模板替换。',
    confirmText: '重新读取',
    cancelText: '继续编辑',
    showCancel: true,
    onConfirm: load,
  })
}
</script>

<template>
  <div class="qsl-space-y-4">
    <VAlert v-if="!canRead" :closable="false" type="info" title="当前无邮件模板使用权限" />
    <RequestState
      :loading="record.loading.value || options.loading.value"
      :failure="record.failure.value || options.failure.value"
      @retry="load"
    />
    <template v-if="ready && canRead">
      <VAlert
        v-if="error"
        :closable="false"
        type="error"
        title="未能完成操作"
        :description="error"
      />
      <VAlert v-if="success" :closable="false" type="success" :title="success" />
      <VAlert
        v-if="pendingCreate"
        :closable="false"
        type="warning"
        title="创建结果尚未确认"
        description="已保留并冻结原创建请求。请核对并重试原请求，避免重复建立模板。"
      />
      <VAlert
        v-if="record.data.value?.auditPending"
        :closable="false"
        type="warning"
        title="模板已保存，审计待补记"
      >
        <template #actions
          ><VButton v-if="canManage" :disabled="busy" @click="retryAudit"
            >重试审计</VButton
          ></template
        >
      </VAlert>
      <EqslTemplateJsonEditor
        v-model="json.text.value"
        :read-only="readOnly"
        :dirty="json.dirty.value"
        :checking="json.busy.value"
        :applied="json.applied.value"
        :error="json.failure.value?.message"
        @confirm="confirmJson"
        @reset="json.reset"
      />
      <VCard title="邮件文字模板">
        <div class="qsl-space-y-4">
          <FormKit
            v-model="form.name"
            type="text"
            label="模板名称"
            :maxlength="128"
            :disabled="readOnly"
          />
          <FormKit v-model="form.enabled" type="checkbox" label="启用模板" :disabled="readOnly" />
          <div v-if="canManage" class="qsl-flex qsl-flex-wrap qsl-items-end qsl-gap-2">
            <FormKit
              v-model="selectedVariable"
              type="select"
              label="通联变量"
              :options="variableOptions"
              :disabled="readOnly"
            />
            <FormKit
              v-model="variableTarget"
              type="select"
              label="插入位置"
              :options="[
                { value: 'subject', label: '标题末尾' },
                { value: 'body', label: '正文末尾' },
              ]"
              :disabled="readOnly"
            />
            <VButton :disabled="readOnly || !selectedVariable" @click="appendVariable"
              >插入变量</VButton
            >
          </div>
          <FormKit
            v-model="form.subject"
            type="text"
            label="邮件标题"
            :maxlength="200"
            :disabled="readOnly"
            help="单行文字，可插入通联变量。"
          />
          <FormKit
            v-model="form.body"
            type="textarea"
            label="邮件正文"
            :maxlength="4000"
            :rows="8"
            :disabled="readOnly"
            help="可留空；按纯文本发送，电子卡图片另作为附件。"
          />
          <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
            <VButton
              v-if="canManage"
              type="secondary"
              :disabled="saveDisabled"
              :loading="busy"
              @click="save"
              >{{ pendingCreate ? '核对并重试原创建请求' : '保存模板' }}</VButton
            >
            <VButton v-if="templateId" :disabled="busy || Boolean(pendingCreate)" @click="reload"
              >重新读取</VButton
            >
            <VButton
              :route="{ name: 'QslEqslMailTemplates', query: { callsignId: instance.callsignId } }"
              >返回列表</VButton
            >
          </div>
        </div>
      </VCard>
      <VCard title="实际通联预览">
        <div class="qsl-space-y-3">
          <VAlert
            v-if="!canPreview"
            :closable="false"
            type="info"
            title="当前不可预览"
            description="需要通联读取与卡片业务操作权限，停用模板仅管理人员可预览。"
          />
          <template v-else>
            <div class="qsl-flex qsl-flex-wrap qsl-items-center qsl-gap-2">
              <VButton @click="qsoPickerVisible = !qsoPickerVisible">{{
                selectedQso ? '更换通联' : '选择通联'
              }}</VButton>
              <VButton :disabled="!selectedQso || preview.loading.value" @click="renderPreview"
                >预览邮件文字</VButton
              >
              <span v-if="selectedQso" class="qsl-text-sm"
                >{{ selectedQso.call || '对方呼号未知' }} ·
                {{
                  displayTimeText(displayQsoTime(selectedQso.qsoDate, selectedQso.timeOn, timeZone))
                }}</span
              >
            </div>
            <EqslTemplateQsoPicker
              v-if="qsoPickerVisible"
              :callsign-id="instance.callsignId"
              @select="chooseQso"
              @access-denied="(failure) => emit('access-denied', failure)"
            />
            <RequestState
              :loading="preview.loading.value"
              :failure="preview.failure.value"
              @retry="renderPreview"
            />
            <div v-if="preview.data.value" class="qsl-space-y-3">
              <VAlert
                v-if="preview.data.value.missingFields.length"
                :closable="false"
                type="warning"
                title="通联变量缺项"
                :description="preview.data.value.missingFields.join('、')"
              />
              <p class="qsl-break-words qsl-font-medium">{{ preview.data.value.subject }}</p>
              <p class="qsl-whitespace-pre-wrap qsl-break-words qsl-text-sm">
                {{ preview.data.value.body || '（正文为空）' }}
              </p>
            </div>
            <p
              v-else-if="!preview.loading.value && !preview.failure.value"
              class="qsl-text-sm qsl-text-gray-500"
            >
              选择通联并预览，修改模板后须重新预览。此处不会发送邮件。
            </p>
          </template>
        </div>
      </VCard>
    </template>
  </div>
</template>
