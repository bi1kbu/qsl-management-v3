<script setup lang="ts">
import type { Attachment } from '@halo-dev/api-client'
import { Dialog, VAlert, VButton, VCard } from '@halo-dev/components'
import { utils } from '@halo-dev/ui-shared'
import { computed, onMounted, ref, shallowRef, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { writeFailure, type CallsignInstance, type Qso, type RequestFailure } from '../api'
import {
  eqslTemplateApi,
  type EqslLayout,
  type EqslTemplate,
  type EqslTemplateDraft,
  type EqslTemplateInput,
  type EqslTemplateOptions,
  type EqslTextBox,
} from '../eqsl-template-api'
import type { EqslBoxGeometry } from '../eqsl-template-geometry'
import EqslTemplateCanvas from '../components/EqslTemplateCanvas.vue'
import EqslTemplateJsonEditor from '../components/EqslTemplateJsonEditor.vue'
import EqslTextAlignmentPicker from '../components/EqslTextAlignmentPicker.vue'
import EqslTemplateQsoPicker from '../components/EqslTemplateQsoPicker.vue'
import MyImageSelector from '../components/MyImageSelector.vue'
import RequestState from '../components/RequestState.vue'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'
import { useEqslPreview } from '../use-eqsl-preview'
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
const options = useScopedRequest<EqslTemplateOptions>()
const record = useScopedRequest<EqslTemplate>()
const name = ref('')
const enabled = ref(true)
const layout = ref<EqslLayout>({ width: 1200, height: 800, backgroundFit: 'COVER', elements: [] })
const attachmentName = ref<string | null>(null)
const currentInput = (): EqslTemplateInput => ({
  name: name.value,
  enabled: enabled.value,
  imageAttachmentName: attachmentName.value,
  layout: layout.value,
})
const json = useEqslTemplateJson<EqslTemplateDraft>(currentInput)
const skippedBackground = ref(false)
const backgroundUrl = ref('')
const imageUnavailable = ref('')
const imageSelectorVisible = ref(false)
const selectedId = ref('')
const selectedBox = computed(() =>
  layout.value.elements.find((item) => item.id === selectedId.value),
)
const selectedVariable = ref('')
const selectedQso = ref<Qso>()
const qsoPickerVisible = ref(false)
const dragging = ref(false)
const saving = ref(false)
const retryingAudit = ref(false)
const error = ref('')
const savedMessage = ref('')
const pendingCreate = shallowRef<Parameters<typeof eqslTemplateApi.create>[1]>()
const uncertainCreate = ref(false)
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
const canPreview = computed(() => canLoadOptions.value && Boolean(options.data.value?.canPreview))
const busy = computed(() => saving.value || retryingAudit.value || json.busy.value)
const readOnly = computed(
  () =>
    !canManage.value ||
    busy.value ||
    Boolean(record.data.value?.auditPending) ||
    Boolean(pendingCreate.value),
)
const preview = useEqslPreview()
const submission = createSubmission()
const fingerprint = () => JSON.stringify(currentInput())
const baseline = ref(fingerprint())
const dirty = computed(
  () => Boolean(pendingCreate.value) || json.dirty.value || baseline.value !== fingerprint(),
)
const saveDisabled = computed(
  () =>
    !canManage.value ||
    busy.value ||
    !ready.value ||
    Boolean(record.data.value?.auditPending) ||
    json.dirty.value ||
    !dirty.value,
)
watch(dirty, (value) => {
  if (value) savedMessage.value = ''
})
useUnsavedForm(dirty, busy)
const fontOptions = computed(
  () => options.data.value?.fonts.map((font) => ({ value: font.id, label: font.label })) || [],
)
const selectedFontOptions = computed(() => {
  const id = selectedBox.value?.fontId
  return id && !fontOptions.value.some((font) => font.value === id)
    ? [...fontOptions.value, { value: id, label: '当前字体（不可新选）' }]
    : fontOptions.value
})
const variableOptions = computed(() => [
  { value: '', label: '选择通联变量' },
  ...(options.data.value?.fields.map((field) => ({
    value: field.id,
    label: `${field.label}${field.unit ? `（${field.unit}）` : ''}`,
  })) || []),
])

function applyDraft(value: EqslTemplateDraft | EqslTemplate) {
  name.value = value.name
  enabled.value = value.enabled
  layout.value = structuredClone(value.layout)
  if (!('imageIgnored' in value && value.imageIgnored)) {
    attachmentName.value = value.image?.attachmentName || null
    backgroundUrl.value = value.image?.url || ''
    imageUnavailable.value = value.image?.unavailableReason || ''
  }
  selectedId.value = value.layout.elements.some((box) => box.id === selectedId.value)
    ? selectedId.value
    : value.layout.elements[0]?.id || ''
}

function applyRecord(value: EqslTemplate) {
  record.data.value = value
  applyDraft(value)
  baseline.value = fingerprint()
  json.reset()
}

async function confirmJson() {
  if (readOnly.value || !json.dirty.value) return
  const value = await json.validate((text) =>
    eqslTemplateApi.validateJson(props.instance.callsignId, text, templateId.value || undefined),
  )
  if (value && canManage.value) {
    applyDraft(value)
    skippedBackground.value = value.imageIgnored
    json.accept()
  }
}

async function load() {
  if (!canRead.value) return
  const [, loaded] = await Promise.all([
    canLoadOptions.value
      ? options.run(() => eqslTemplateApi.options(props.instance.callsignId))
      : options.clear(),
    templateId.value
      ? record.run(() => eqslTemplateApi.get(props.instance.callsignId, templateId.value))
      : Promise.resolve(undefined),
  ])
  if (loaded) applyRecord(loaded)
}
onMounted(load)
watch([options.failure, record.failure, preview.failure, json.failure], (failures) => {
  for (const failure of failures) if (failure?.forbidden) emit('access-denied', failure)
})
watch(preview.failure, (failure) => {
  const affectedBox = layout.value.elements.find((box) => failure?.message.includes(box.id))
  if (affectedBox) selectedId.value = affectedBox.id
})

function refreshPreview() {
  if (!ready.value || !canPreview.value || !selectedQso.value || !attachmentName.value) {
    preview.clear()
    return
  }
  if (dragging.value) {
    preview.invalidate()
    return
  }
  const body = {
    templateId: templateId.value || undefined,
    qsoId: selectedQso.value.qsoId,
    imageAttachmentName: attachmentName.value,
    layout: JSON.parse(JSON.stringify(layout.value)) as EqslLayout,
  }
  preview.schedule((signal) => eqslTemplateApi.preview(props.instance.callsignId, body, signal))
}
watch(
  [() => selectedQso.value?.qsoId, () => props.instance.callsignId, attachmentName, canPreview],
  (current, previous) => {
    preview.clear()
    if (!canPreview.value || current[1] !== previous[1]) {
      qsoPickerVisible.value = false
      selectedQso.value = undefined
    }
  },
  { flush: 'sync' },
)
watch([layout, attachmentName, selectedQso, dragging, ready, canPreview], refreshPreview, {
  deep: true,
})

function pickImage(attachment: Attachment) {
  if (readOnly.value) return
  const mediaType = attachment.spec.mediaType
  if (mediaType !== 'image/png' && mediaType !== 'image/jpeg') {
    error.value = '底图请选择 PNG 或 JPEG 图片。'
    return
  }
  attachmentName.value = attachment.metadata.name
  backgroundUrl.value = utils.attachment.getUrl(attachment) || ''
  imageUnavailable.value = ''
  savedMessage.value = ''
  error.value = ''
}

function addBox() {
  if (readOnly.value || !options.data.value?.fonts.length) return
  const width = Math.min(500, Math.max(1, layout.value.width))
  const height = Math.min(100, Math.max(1, layout.value.height))
  const box: EqslTextBox = {
    id: crypto.randomUUID(),
    content: '新文本',
    x: 0,
    y: 0,
    width,
    height,
    fontId: options.data.value.fonts[0]!.id,
    fontSize: 32,
    color: '#000000',
    bold: false,
    italic: false,
    alignment: 'LEFT',
    verticalAlignment: 'TOP',
  }
  layout.value.elements.push(box)
  selectedId.value = box.id
}

function changeAlignment(value: {
  alignment: EqslTextBox['alignment']
  verticalAlignment: NonNullable<EqslTextBox['verticalAlignment']>
}) {
  if (readOnly.value || !selectedBox.value) return
  Object.assign(selectedBox.value, value)
}

function changeGeometry(id: string, geometry: EqslBoxGeometry) {
  if (readOnly.value) return
  const box = layout.value.elements.find((item) => item.id === id)
  if (box) Object.assign(box, geometry)
}

function removeBox() {
  if (readOnly.value || !selectedBox.value) return
  layout.value.elements = layout.value.elements.filter((item) => item.id !== selectedId.value)
  selectedId.value = layout.value.elements[0]?.id || ''
}

function appendVariable() {
  if (readOnly.value || !selectedBox.value || !selectedVariable.value) return
  selectedBox.value.content += `{{${selectedVariable.value}}}`
}

function chooseQso(qso: Qso) {
  selectedQso.value = qso
  qsoPickerVisible.value = false
}

async function save() {
  if (saveDisabled.value) return
  saving.value = true
  error.value = ''
  savedMessage.value = ''
  try {
    const body = JSON.parse(fingerprint()) as EqslTemplateInput
    const current = record.data.value
    let result: EqslTemplate
    if (current) {
      result = await eqslTemplateApi.update(props.instance.callsignId, current.id, {
        ...body,
        version: current.version,
        businessRevision: current.businessRevision,
      })
    } else {
      if (!pendingCreate.value)
        pendingCreate.value = { ...body, requestId: submission.forBody(body) }
      result = await eqslTemplateApi.create(props.instance.callsignId, pendingCreate.value)
    }
    applyRecord(result)
    pendingCreate.value = undefined
    uncertainCreate.value = false
    savedMessage.value = result.auditPending ? '模板已保存，审计待补记。' : '模板已保存。'
    if (!templateId.value) {
      saving.value = false
      await router.replace({
        name: 'QslEqslTemplateEdit',
        params: { templateId: result.id },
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
  retryingAudit.value = true
  error.value = ''
  try {
    applyRecord(await eqslTemplateApi.retryAudit(props.instance.callsignId, record.data.value.id))
  } catch (cause) {
    const failure = writeFailure(cause)
    error.value = failure.message
    if (failure.forbidden) emit('access-denied', failure)
  } finally {
    retryingAudit.value = false
  }
}

function reload() {
  if (busy.value) return
  if (!dirty.value) {
    void load()
    return
  }
  Dialog.warning({
    title: '放弃修改并重新读取？',
    description: '当前未保存的排版将被已保存模板替换。',
    confirmText: '重新读取',
    cancelText: '继续编辑',
    showCancel: true,
    onConfirm: () => {
      void load()
    },
  })
}
</script>

<template>
  <div class="qsl-space-y-4">
    <VAlert
      v-if="!canRead"
      :closable="false"
      type="info"
      title="当前无模板使用权限"
      description="请联系呼号管理员授予卡片业务操作权限。"
    />
    <template v-else>
      <RequestState
        :loading="options.loading.value"
        :failure="options.failure.value"
        @retry="load"
      />
      <RequestState :loading="record.loading.value" :failure="record.failure.value" @retry="load" />
      <VAlert
        v-if="error"
        :closable="false"
        type="error"
        title="请核对操作结果"
        :description="error"
        role="alert"
      />
      <VAlert v-if="savedMessage" :closable="false" type="success" :title="savedMessage" />
      <VAlert
        v-if="pendingCreate && !saving"
        :closable="false"
        type="warning"
        title="原模板创建请求已保留"
        description="模板是否创建成功尚未确认，填写的内容已保留。恢复操作后，请先核对本次结果，再继续编辑。"
      />
      <VAlert
        v-if="record.data.value?.auditPending"
        :closable="false"
        type="warning"
        title="模板已保存，审计待补记"
      >
        <template v-if="canManage" #actions
          ><VButton :loading="retryingAudit" :disabled="busy" @click="retryAudit"
            >补记审计</VButton
          ></template
        >
      </VAlert>
      <template v-if="ready">
        <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
          <VButton
            v-if="canManage"
            type="secondary"
            :loading="saving"
            :disabled="saveDisabled"
            @click="save"
            >{{ pendingCreate ? '核对并重试原创建请求' : '保存模板' }}</VButton
          >
          <VButton v-if="templateId" :disabled="busy" @click="reload">重新读取</VButton>
          <VButton
            :disabled="busy"
            :route="{ name: 'QslEqslTemplates', query: { callsignId: instance.callsignId } }"
            >返回模板列表</VButton
          >
        </div>
        <EqslTemplateJsonEditor
          v-model="json.text.value"
          :read-only="readOnly"
          :dirty="json.dirty.value"
          :checking="json.busy.value"
          :applied="json.applied.value"
          :error="json.failure.value?.message"
          @confirm="confirmJson"
          @reset="json.reset"
        >
          <template v-if="skippedBackground" #applied>
            已忽略不可用的底图并应用其余参数。
            {{ attachmentName ? '已保留当前底图。' : '可另选底图。' }}
          </template>
        </EqslTemplateJsonEditor>
        <div class="eqsl-editor-grid qsl-grid qsl-gap-4">
          <div class="qsl-min-w-0 qsl-space-y-4">
            <VCard :title="name || (templateId ? '电子卡模板' : '新建电子卡模板')">
              <EqslTemplateCanvas
                :layout="layout"
                :selected-id="selectedId"
                :background-url="backgroundUrl"
                :preview-url="preview.url.value"
                :preview-stale="preview.stale.value"
                :disabled="readOnly"
                @select="(id) => (selectedId = id)"
                @change="changeGeometry"
                @interaction="(value) => (dragging = value)"
              />
              <p v-if="imageUnavailable" class="qsl-mt-2 qsl-text-sm qsl-text-red-600">
                {{ imageUnavailable }}
              </p>
              <RequestState
                :loading="preview.loading.value"
                :failure="preview.failure.value"
                @retry="refreshPreview"
              />
              <p
                v-if="preview.stale.value"
                role="status"
                class="qsl-mt-2 qsl-text-xs qsl-text-amber-700"
              >
                {{
                  preview.failure.value
                    ? '预览更新失败，当前为上次预览。'
                    : dragging
                      ? '排版已变化，松开后更新；当前为上次预览。'
                      : '正在更新，当前为上次预览。'
                }}
              </p>
              <div class="qsl-mt-3 qsl-flex qsl-flex-wrap qsl-items-center qsl-gap-2">
                <VButton
                  v-if="canPreview"
                  :disabled="busy"
                  @click="qsoPickerVisible = !qsoPickerVisible"
                  >{{
                    qsoPickerVisible
                      ? '收起通联选择'
                      : selectedQso
                        ? '更换预览通联'
                        : '选择通联预览'
                  }}</VButton
                >
                <VButton
                  v-if="selectedQso && canPreview"
                  :disabled="busy || preview.updating.value"
                  @click="refreshPreview"
                  >重新生成预览</VButton
                >
              </div>
              <p v-if="selectedQso" class="qsl-mt-2 qsl-text-sm">
                {{ selectedQso.stationCallsign || '我方呼号未知' }} →
                {{ selectedQso.call || '对方呼号未知' }} ·
                {{
                  displayTimeText(displayQsoTime(selectedQso.qsoDate, selectedQso.timeOn, timeZone))
                }}
                · {{ selectedQso.band || '波段未知' }} / {{ selectedQso.mode || '模式未知' }}
              </p>
              <p v-else class="qsl-mt-2 qsl-text-xs qsl-text-gray-500">尚未选择预览通联。</p>
              <p v-if="!canPreview" class="qsl-mt-2 qsl-text-xs qsl-text-gray-500">
                当前无实际通联预览权限。
              </p>
              <p
                v-if="selectedQso && !attachmentName"
                class="qsl-mt-2 qsl-text-xs qsl-text-gray-500"
              >
                选择底图后生成预览。
              </p>
            </VCard>
            <VCard v-if="qsoPickerVisible && canPreview" title="选择一条实际通联"
              ><EqslTemplateQsoPicker
                :callsign-id="instance.callsignId"
                :selected-id="selectedQso?.qsoId"
                @select="chooseQso"
                @access-denied="(failure) => emit('access-denied', failure)"
            /></VCard>
          </div>
          <div class="qsl-min-w-0 qsl-space-y-4">
            <VCard title="模板设置">
              <fieldset :disabled="readOnly" class="qsl-space-y-3">
                <FormKit v-model="name" type="text" label="模板名称 *" :delay="0" />
                <FormKit v-model="enabled" type="checkbox" label="可用于新建电子卡" :delay="0" />
                <div class="qsl-grid qsl-grid-cols-2 qsl-gap-3">
                  <FormKit
                    type="number"
                    label="画布宽度（px）"
                    :model-value="layout.width"
                    min="1"
                    :max="options.data.value?.limits.maxDimension"
                    :delay="0"
                    @update:model-value="(value: unknown) => (layout.width = Number(value))"
                  />
                  <FormKit
                    type="number"
                    label="画布高度（px）"
                    :model-value="layout.height"
                    min="1"
                    :max="options.data.value?.limits.maxDimension"
                    :delay="0"
                    @update:model-value="(value: unknown) => (layout.height = Number(value))"
                  />
                </div>
                <FormKit
                  v-model="layout.backgroundFit"
                  type="select"
                  label="底图适配"
                  :options="[
                    { value: 'COVER', label: '填满画布（边缘裁切）' },
                    { value: 'CONTAIN', label: '完整显示（保留空白）' },
                  ]"
                  :delay="0"
                />
                <VButton :disabled="readOnly" @click="imageSelectorVisible = true">{{
                  attachmentName ? '更换底图' : '选择本人底图'
                }}</VButton>
                <p class="qsl-text-xs qsl-text-gray-500">使用本人本地附件中的 PNG 或 JPEG 图片。</p>
              </fieldset>
            </VCard>
            <VCard title="文字排版">
              <div class="qsl-space-y-3">
                <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
                  <VButton
                    :disabled="
                      readOnly ||
                      !fontOptions.length ||
                      layout.elements.length >= (options.data.value?.limits.maxTextBoxes || 0)
                    "
                    @click="addBox"
                    >添加文本框</VButton
                  >
                  <VButton v-if="selectedBox && !readOnly" type="danger" @click="removeBox"
                    >删除文本框</VButton
                  >
                </div>
                <FormKit
                  v-if="layout.elements.length"
                  v-model="selectedId"
                  type="select"
                  label="选中文本框"
                  :options="
                    layout.elements.map((box, index) => ({
                      value: box.id,
                      label: `${index + 1} · ${box.content.slice(0, 35) || '空文本框'}`,
                    }))
                  "
                  :delay="0"
                />
                <fieldset v-if="selectedBox" :disabled="readOnly" class="qsl-space-y-3">
                  <FormKit
                    v-model="selectedBox.content"
                    type="textarea"
                    label="固定文字或通联变量"
                    :maxlength="options.data.value?.limits.maxTextLength"
                    :delay="0"
                  />
                  <div class="qsl-flex qsl-flex-wrap qsl-items-end qsl-gap-2">
                    <FormKit
                      v-model="selectedVariable"
                      type="select"
                      label="通联变量"
                      :options="variableOptions"
                      :delay="0"
                    /><VButton :disabled="readOnly || !selectedVariable" @click="appendVariable"
                      >追加变量</VButton
                    >
                  </div>
                  <div class="qsl-grid qsl-grid-cols-2 qsl-gap-3">
                    <FormKit
                      v-for="field in [
                        { key: 'x', label: '横坐标' },
                        { key: 'y', label: '纵坐标' },
                        { key: 'width', label: '宽度' },
                        { key: 'height', label: '高度' },
                      ] as const"
                      :key="field.key"
                      type="number"
                      :label="`${field.label}（px）`"
                      :model-value="selectedBox[field.key]"
                      :delay="0"
                      @update:model-value="
                        (value: unknown) => {
                          if (selectedBox) selectedBox[field.key] = Number(value)
                        }
                      "
                    />
                  </div>
                  <FormKit
                    v-model="selectedBox.fontId"
                    type="select"
                    label="字体"
                    :options="selectedFontOptions"
                    :delay="0"
                  />
                  <div class="qsl-grid qsl-grid-cols-2 qsl-gap-3">
                    <FormKit
                      type="number"
                      label="字号（px）"
                      :model-value="selectedBox.fontSize"
                      min="1"
                      :max="options.data.value?.limits.maxFontSize"
                      :delay="0"
                      @update:model-value="
                        (value: unknown) => {
                          if (selectedBox) selectedBox.fontSize = Number(value)
                        }
                      "
                    />
                    <FormKit v-model="selectedBox.color" type="color" label="文字颜色" :delay="0" />
                  </div>
                  <div class="qsl-flex qsl-flex-wrap qsl-gap-4">
                    <FormKit
                      v-model="selectedBox.bold"
                      type="checkbox"
                      label="粗体"
                      :delay="0"
                    /><FormKit
                      v-model="selectedBox.italic"
                      type="checkbox"
                      label="斜体"
                      :delay="0"
                    />
                  </div>
                  <EqslTextAlignmentPicker
                    :alignment="selectedBox.alignment"
                    :vertical-alignment="selectedBox.verticalAlignment"
                    :disabled="readOnly"
                    @change="changeAlignment"
                  />
                </fieldset>
                <p v-else class="qsl-text-xs qsl-text-gray-500">添加文本框后编辑内容和位置。</p>
              </div>
            </VCard>
          </div>
        </div>
      </template>
    </template>
    <MyImageSelector
      v-if="imageSelectorVisible"
      selection-help="请选择本人上传的本地 PNG 或 JPEG 图片作为底图。模板供当前实例有权成员使用。"
      @select="pickImage"
      @close="imageSelectorVisible = false"
    />
  </div>
</template>

<style scoped>
.eqsl-editor-grid {
  grid-template-columns: minmax(0, 1fr) minmax(18rem, 22rem);
}
@media (max-width: 1050px) {
  .eqsl-editor-grid {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
