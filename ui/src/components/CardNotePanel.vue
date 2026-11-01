<script setup lang="ts">
import { Dialog, Toast, VAlert, VButton, VCard, VModal } from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import type { CallsignInstance, RequestFailure } from '../api'
import { writeFailure } from '../api'
import { cardApi, type CardActions, type CardNote } from '../card-api'
import { cardActionAllowed } from '../card-presentation'
import { displayInstant, displayTimeText } from '../time-display'
import { useScopedRequest } from '../use-scoped-request'
import { useTimeDisplay } from '../use-time-display'
import RequestState from './RequestState.vue'

const props = defineProps<{
  instance: CallsignInstance
  cardId: string
  cardVersion?: number
  actions?: CardActions
  disabled: boolean
  refreshToken: number
}>()
const emit = defineEmits<{
  dirty: [value: boolean]
  busy: [value: boolean]
  saved: []
  refresh: []
  'access-denied': [failure: RequestFailure]
}>()
const note = useScopedRequest<CardNote>()
const { timeZone } = useTimeDisplay()
const editing = ref(false)
const draft = ref('')
const original = ref('')
const saving = ref(false)
const error = ref('')
const needsReload = ref(false)
const dirty = computed(() => editing.value && draft.value !== original.value)
const versionChanged = computed(
  () =>
    note.data.value !== undefined &&
    props.cardVersion !== undefined &&
    note.data.value.version !== props.cardVersion,
)
const canEdit = computed(
  () =>
    props.instance.permissions.canContinueCards &&
    cardActionAllowed(props.actions, 'EDIT_NOTE', props.cardVersion) &&
    note.data.value?.version === props.cardVersion &&
    !props.disabled &&
    !saving.value &&
    !note.loading.value &&
    !needsReload.value,
)
watch(dirty, (value) => emit('dirty', value), { immediate: true })
watch(saving, (value) => emit('busy', value), { immediate: true })

async function readNote(preserveDraft = false) {
  const callsignId = props.instance.callsignId
  const cardId = props.cardId
  const wasUncertain = needsReload.value
  const result = await note.run(() => cardApi.note(callsignId, cardId))
  if (callsignId !== props.instance.callsignId || cardId !== props.cardId) return
  if (result) {
    original.value = result.text ?? ''
    if (!preserveDraft) draft.value = original.value
    needsReload.value = false
    if (wasUncertain && preserveDraft && draft.value === original.value) {
      editing.value = false
      error.value = ''
      Toast.success('已核对独立说明的实际保存结果。')
    } else if (wasUncertain && preserveDraft) {
      error.value = '实际说明与保留的输入不同。请核对后再次保存。'
    } else {
      error.value = ''
    }
    if (props.cardVersion !== undefined && result.version > props.cardVersion) emit('refresh')
  } else if (note.failure.value?.forbidden) {
    const failure = note.failure.value
    editing.value = false
    draft.value = ''
    original.value = ''
    error.value = ''
    emit('access-denied', failure)
  }
}

watch(
  [() => props.instance.callsignId, () => props.cardId],
  () => {
    note.clear()
    editing.value = false
    draft.value = ''
    original.value = ''
    error.value = ''
    needsReload.value = false
    void readNote()
  },
  { immediate: true },
)
watch(
  () => props.refreshToken,
  () => {
    if (!dirty.value && !saving.value) void readNote()
  },
)

function openEditor() {
  if (!canEdit.value) return
  draft.value = note.data.value?.text ?? ''
  original.value = draft.value
  error.value = ''
  editing.value = true
}

function closeEditor() {
  if (saving.value) return
  if (!dirty.value) {
    editing.value = false
    error.value = ''
    return
  }
  Dialog.warning({
    title: '放弃尚未保存的说明？',
    description: '输入的说明将被丢弃。',
    confirmText: '放弃修改',
    cancelText: '继续填写',
    showCancel: true,
    onConfirm: () => {
      const mustReload = needsReload.value
      editing.value = false
      draft.value = original.value
      error.value = ''
      if (mustReload) void readNote()
    },
  })
}

async function save() {
  if (!canEdit.value || !note.data.value || !dirty.value) return
  if (draft.value.length > 2000) {
    error.value = '独立说明不能超过 2000 字。'
    return
  }
  saving.value = true
  error.value = ''
  try {
    const result = await cardApi.updateNote(props.instance.callsignId, props.cardId, {
      version: note.data.value.version,
      text: draft.value.trim() ? draft.value : null,
    })
    note.data.value = result
    original.value = result.text ?? ''
    draft.value = original.value
    editing.value = false
    needsReload.value = false
    Toast.success('独立说明已保存。')
    emit('saved')
  } catch (cause) {
    const failure = writeFailure(cause)
    error.value = failure.message
    if (failure.forbidden) {
      note.clear()
      editing.value = false
      draft.value = ''
      original.value = ''
      emit('access-denied', failure)
    } else {
      needsReload.value = true
      emit('refresh')
    }
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <VCard title="独立说明">
    <RequestState
      :loading="note.loading.value"
      :failure="note.failure.value"
      @retry="readNote(dirty)"
    />
    <VAlert
      v-if="versionChanged && !note.loading.value"
      :closable="false"
      type="warning"
      title="说明版本已变化"
      description="请重新读取当前说明后再编辑。"
    >
      <template #actions>
        <VButton :disabled="saving" @click="readNote(dirty)">重新读取并核对</VButton>
      </template>
    </VAlert>
    <template v-if="note.data.value">
      <p class="qsl-whitespace-pre-wrap qsl-break-words qsl-text-sm qsl-text-gray-700">
        {{ note.data.value.text || '暂无独立说明。' }}
      </p>
      <p
        v-if="note.data.value.updatedBy && note.data.value.updatedAt"
        class="qsl-mt-2 qsl-text-xs qsl-text-gray-500"
      >
        最近说明修改：{{ note.data.value.updatedBy }} ·
        {{ displayTimeText(displayInstant(note.data.value.updatedAt, timeZone)) }}
      </p>
      <p class="qsl-mt-2 qsl-text-xs qsl-text-gray-500">
        独立说明不更改卡面快照、打印内容或公开收件确认。
      </p>
      <VButton
        v-if="instance.permissions.canContinueCards"
        class="qsl-mt-3"
        :disabled="!canEdit"
        @click="openEditor"
        >编辑独立说明</VButton
      >
    </template>
  </VCard>
  <VModal
    v-if="editing"
    title="编辑独立说明"
    :width="540"
    :mount-to-body="true"
    :layer-closable="false"
    @close="closeEditor"
  >
    <div class="qsl-space-y-3">
      <VAlert
        v-if="versionChanged && !error"
        :closable="false"
        type="warning"
        title="卡片状态已变化"
        description="输入已保留。请重新读取当前说明，再核对并保存。"
      >
        <template #actions>
          <VButton :disabled="saving || note.loading.value" @click="readNote(true)"
            >重新读取并核对</VButton
          >
        </template>
      </VAlert>
      <VAlert
        v-if="error"
        :closable="false"
        type="error"
        title="说明未确认保存"
        :description="error"
        role="alert"
      >
        <template #actions>
          <VButton :disabled="saving || note.loading.value" @click="readNote(true)"
            >重新读取并核对</VButton
          >
        </template>
      </VAlert>
      <FormKit
        v-model="draft"
        type="textarea"
        label="独立说明"
        maxlength="2000"
        :disabled="saving"
        :delay="0"
        help="纯文本，最多 2000 字；清空后保存也会留下审计记录。"
      />
      <p class="qsl-text-xs qsl-text-gray-500">{{ draft.length }}/2000</p>
    </div>
    <template #footer>
      <div class="qsl-flex qsl-gap-3">
        <VButton
          type="secondary"
          :loading="saving"
          :disabled="!dirty || !canEdit || draft.length > 2000"
          @click="save"
          >保存说明</VButton
        >
        <VButton :disabled="saving" @click="closeEditor">取消</VButton>
      </div>
    </template>
  </VModal>
</template>
