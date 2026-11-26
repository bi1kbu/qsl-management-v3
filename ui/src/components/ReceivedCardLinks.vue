<script setup lang="ts">
import { Toast, VAlert, VButton, VCard } from '@halo-dev/components'
import { computed, onScopeDispose, ref, watch } from 'vue'
import { writeFailure, type CallsignInstance, type RequestFailure } from '../api'
import { cardTypeText } from '../card-presentation'
import {
  receivedCardApi,
  commandMustKeepOriginal,
  type ReceivedCardLinks,
  type ReceivedLinkView,
  type ReceivedUnlinkInput,
} from '../received-card-api'
import { displayInstant, displayTimeText } from '../time-display'
import { useTimeDisplay } from '../use-time-display'
import { createSubmission } from '../submission'
import { useScopedRequest } from '../use-scoped-request'
import ReceivedCardLinkEditor from './ReceivedCardLinkEditor.vue'
import RequestState from './RequestState.vue'

const props = defineProps<{
  instance: CallsignInstance
  receivedId: string
  disabled: boolean
  softDeleted: boolean
  refreshToken: number
}>()
const emit = defineEmits<{
  'access-denied': [failure: RequestFailure]
  changed: []
  busy: [value: boolean]
  dirty: [value: boolean]
  available: [value: boolean]
}>()
const links = useScopedRequest<ReceivedCardLinks>()
const { timeZone } = useTimeDisplay()
const reason = ref('')
const error = ref('')
const unlinking = ref(false)
const editorBusy = ref(false)
const editorDirty = ref(false)
const pending = ref<{ cardId: string; input: ReceivedUnlinkInput }>()
const uncertain = ref(false)
const submission = createSubmission()
const current = computed(() => links.data.value?.items.find((item) => item.current))
const busy = computed(() => unlinking.value || editorBusy.value)
const dirty = computed(() => editorDirty.value || !!reason.value || !!pending.value)
watch(busy, (value) => emit('busy', value))
watch(dirty, (value) => emit('dirty', value))
onScopeDispose(() => {
  emit('busy', false)
  emit('dirty', false)
  emit('available', false)
})
watch([links.data, links.loading, links.failure], () =>
  emit(
    'available',
    !!links.data.value && !current.value && !links.loading.value && !links.failure.value,
  ),
)
watch(links.failure, (failure) => {
  if (failure?.forbidden) emit('access-denied', failure)
})
const load = () =>
  links.run(() => receivedCardApi.forReceived(props.instance.callsignId, props.receivedId))
watch([() => props.instance.callsignId, () => props.receivedId, () => props.refreshToken], load, {
  immediate: true,
})
async function changed() {
  await load()
  emit('changed')
}
async function unlink(link: ReceivedLinkView) {
  if (
    props.disabled ||
    busy.value ||
    !props.instance.permissions.p03Manage ||
    !link.cardId ||
    link.cardVersion === null
  )
    return
  if (!pending.value) {
    if (!reason.value.trim()) {
      error.value = '请填写解除关联原因。'
      return
    }
    const body = { cardVersion: link.cardVersion, reason: reason.value }
    pending.value = { cardId: link.cardId, input: { ...body, requestId: submission.forBody(body) } }
  }
  unlinking.value = true
  error.value = ''
  try {
    await receivedCardApi.unlink(
      props.instance.callsignId,
      props.receivedId,
      pending.value.cardId,
      pending.value.input,
    )
    pending.value = undefined
    uncertain.value = false
    reason.value = ''
    submission.reset()
    Toast.success('当前关联已解除，历史保留。需要改关联时请再选择另一张卡。')
    await changed()
  } catch (cause) {
    const failure = writeFailure(cause)
    error.value = failure.message
    uncertain.value = commandMustKeepOriginal(uncertain.value, failure.status)
    if (!uncertain.value) {
      pending.value = undefined
      submission.reset()
    }
    if (failure.forbidden && !uncertain.value) emit('access-denied', failure)
  } finally {
    unlinking.value = false
  }
}
</script>
<template>
  <VCard title="我方卡片关联与历史">
    <VButton :disabled="disabled || busy || !!pending || editorDirty" @click="load"
      >重新读取关联状态</VButton
    >
    <RequestState :loading="links.loading.value" :failure="links.failure.value" @retry="load" />
    <VAlert
      v-if="error"
      type="error"
      :closable="false"
      title="解除关联未完成，请核对"
      :description="error"
    />
    <VAlert
      v-if="pending"
      type="warning"
      :closable="false"
      title="原解除请求已保留"
      description="已保留填写的解除原因。恢复操作后，请先核对原解除结果。"
    />
    <template v-if="links.data.value">
      <p v-if="!current" class="qsl-mb-3 qsl-text-sm qsl-text-gray-600">当前未关联我方卡片。</p>
      <div v-if="!current && reason" class="qsl-space-y-2 qsl-text-sm">
        <p class="qsl-whitespace-pre-wrap">原解除原因输入已保留：{{ reason }}</p>
        <VButton :disabled="busy || !!pending" @click="reason = ''">放弃解除原因输入</VButton>
      </div>
      <div
        v-for="(link, index) in links.data.value.items"
        :key="index"
        class="qsl-space-y-2 qsl-border-b qsl-py-3 qsl-text-sm"
      >
        <p>
          {{ link.current ? '当前关联' : '历史关联'
          }}<template v-if="link.viewable">
            · {{ cardTypeText(link.type ?? undefined) }} · {{ link.designName
            }}<span v-if="link.deleted"> · 卡片已软删除</span
            ><span v-if="link.voided"> · 卡片已作废（保留耗用）</span
            ><span v-if="link.released"> · 卡片已释放</span></template
          >
        </p>
        <p v-if="!link.viewable" class="qsl-text-gray-500">对端记录无查看权限，关联仍保留。</p>
        <template v-else>
          <p>
            {{ link.actor || '操作者未知' }} ·
            {{ link.at ? displayTimeText(displayInstant(link.at, timeZone)) : '时间未知' }}
          </p>
          <p v-if="link.reason" class="qsl-whitespace-pre-wrap">关联原因：{{ link.reason }}</p>
          <p v-if="link.unlink" class="qsl-whitespace-pre-wrap">
            解除：{{ link.unlink.actor }} ·
            {{ displayTimeText(displayInstant(link.unlink.at, timeZone)) }} ·
            {{ link.unlink.reason }}
          </p>
          <VButton
            v-if="link.cardId"
            :disabled="busy || dirty"
            :route="{
              name: 'QslCardDetail',
              params: { cardId: link.cardId },
              query: { callsignId: instance.callsignId },
            }"
            >查看我方卡片</VButton
          >
          <template v-if="link.current && instance.permissions.p03Manage">
            <FormKit
              v-model="reason"
              type="textarea"
              label="解除关联原因 *"
              maxlength="2000"
              :disabled="disabled || busy || !!pending"
              :delay="0"
            />
            <VButton
              type="danger"
              :loading="unlinking"
              :disabled="disabled || busy || (!pending && !reason.trim())"
              @click="unlink(link)"
              >{{ pending ? '重试原解除请求' : '确认解除当前关联' }}</VButton
            >
          </template>
        </template>
      </div>
      <p class="qsl-mt-3 qsl-text-xs qsl-text-gray-500">
        软删除保留当前关系。释放我方卡片会解除当前关系并保留历史。更正资料产生差异时，须先解除关联。
      </p>
    </template>
  </VCard>
  <ReceivedCardLinkEditor
    v-if="links.data.value && !current && !softDeleted && instance.permissions.p03Operate"
    :instance="instance"
    :received-id="receivedId"
    :disabled="disabled || unlinking"
    @changed="changed"
    @busy="editorBusy = $event"
    @dirty="editorDirty = $event"
    @access-denied="emit('access-denied', $event)"
  />
</template>
