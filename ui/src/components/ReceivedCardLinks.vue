<script setup lang="ts">
import { Toast, VAlert, VButton, VCard } from '@halo-dev/components'
import { computed, onScopeDispose, ref, watch } from 'vue'
import { writeFailure, type CallsignInstance, type RequestFailure } from '../api'
import { cardTypeText } from '../card-presentation'
import {
  receivedCardApi,
  commandMustKeepOriginal,
  type ReceivedCardLinks,
  type ReceivedMatching,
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
const matching = useScopedRequest<ReceivedMatching>()
const { timeZone } = useTimeDisplay()
const reason = ref('')
const error = ref('')
const unlinking = ref(false)
const matchingBusy = ref(false)
const resumingMove = ref(false)
const editorBusy = ref(false)
const editorDirty = ref(false)
const pending = ref<{ cardId: string; input: ReceivedUnlinkInput }>()
const uncertain = ref(false)
const submission = createSubmission()
const current = computed(() => links.data.value?.items.filter((item) => item.current) ?? [])
const unlinkSource = ref<ReceivedLinkView>()
const moveSource = ref<ReceivedLinkView>()
const activeMove = computed(() => links.data.value?.pendingMove)
const busy = computed(
  () => unlinking.value || editorBusy.value || matchingBusy.value || resumingMove.value,
)
const dirty = computed(() => editorDirty.value || !!reason.value || !!pending.value)
const matchLabel = computed(() => {
  switch (matching.data.value?.status) {
    case 'LINKED':
      return '已有当前关联'
    case 'UNMATCHED':
      return '没有符合条件的匹配候选'
    case 'CANDIDATES':
      return '有匹配候选可供选择'
    case 'MANUAL':
      return '请人工选择关联卡片'
    case 'PENDING':
      return '收卡匹配待继续'
  }
})
const available = computed(
  () =>
    !!links.data.value &&
    !links.loading.value &&
    !links.failure.value &&
    !!matching.data.value &&
    matching.data.value.status !== 'UNAVAILABLE' &&
    !activeMove.value,
)
const canRematch = computed(
  () =>
    props.instance.permissions.p03Operate &&
    available.value &&
    ['UNMATCHED', 'CANDIDATES', 'PENDING'].includes(matching.data.value?.status ?? ''),
)
watch(busy, (value) => emit('busy', value))
watch(dirty, (value) => emit('dirty', value))
onScopeDispose(() => {
  emit('busy', false)
  emit('dirty', false)
  emit('available', false)
})
watch(available, (value) => emit('available', value))
watch([links.failure, matching.failure], (failures) => {
  for (const failure of failures) if (failure?.forbidden) emit('access-denied', failure)
})
const load = () =>
  Promise.all([
    links.run(() => receivedCardApi.forReceived(props.instance.callsignId, props.receivedId)),
    matching.run(() => receivedCardApi.matching(props.instance.callsignId, props.receivedId)),
  ])
watch([() => props.instance.callsignId, () => props.receivedId, () => props.refreshToken], load, {
  immediate: true,
})
async function changed() {
  moveSource.value = undefined
  await load()
  emit('changed')
}
async function rematch() {
  if (props.disabled || busy.value || dirty.value || !canRematch.value || !matching.data.value)
    return
  matchingBusy.value = true
  error.value = ''
  try {
    await receivedCardApi.rematch(
      props.instance.callsignId,
      props.receivedId,
      matching.data.value.receivedVersion,
    )
    await changed()
  } catch (cause) {
    const failure = writeFailure(cause)
    error.value = failure.message
    await load()
    if (failure.forbidden) emit('access-denied', failure)
  } finally {
    matchingBusy.value = false
  }
}
async function resumeMove() {
  if (props.disabled || busy.value || !activeMove.value) return
  resumingMove.value = true
  error.value = ''
  try {
    await receivedCardApi.resumeMove(
      props.instance.callsignId,
      props.receivedId,
      activeMove.value.requestId,
    )
    Toast.success('关联已移动')
    await changed()
  } catch (cause) {
    const failure = writeFailure(cause)
    error.value = failure.message
    await load()
    if (failure.forbidden) emit('access-denied', failure)
  } finally {
    resumingMove.value = false
  }
}
function beginUnlink(link: ReceivedLinkView) {
  moveSource.value = undefined
  unlinkSource.value = link
  reason.value = ''
  error.value = ''
}
function cancelUnlink() {
  unlinkSource.value = undefined
  reason.value = ''
}
function beginMove(link: ReceivedLinkView) {
  unlinkSource.value = undefined
  moveSource.value = link
  reason.value = ''
  error.value = ''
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
    unlinkSource.value = undefined
    submission.reset()
    Toast.success('当前关联已解除')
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
      title="操作未完成，请核对"
      :description="error"
    />
    <VAlert
      v-if="pending"
      type="warning"
      :closable="false"
      title="原解除请求已保留"
      description="已保留填写的解除原因。恢复操作后，请先核对原解除结果。"
    />
    <VAlert v-if="activeMove" type="warning" :closable="false" title="有一条卡片迁移待续办" />
    <VButton
      v-if="activeMove"
      :disabled="disabled || busy"
      :loading="resumingMove"
      @click="resumeMove"
    >
      继续迁移卡片
    </VButton>
    <RequestState
      :loading="matching.loading.value"
      :failure="matching.failure.value"
      @retry="load"
    />
    <div v-if="matchLabel" class="qsl-my-3 qsl-space-y-2 qsl-text-sm">
      <p>{{ matchLabel }}</p>
      <VButton
        v-if="canRematch"
        :disabled="disabled || busy || dirty || !!moveSource || !!unlinkSource"
        :loading="matchingBusy"
        @click="rematch"
      >
        {{ matching.data.value?.status === 'PENDING' ? '继续匹配' : '重新匹配' }}
      </VButton>
    </div>
    <template v-if="links.data.value">
      <p class="qsl-mb-3 qsl-text-sm qsl-text-gray-600">当前关联 {{ current.length }} 张我方卡片</p>
      <div
        v-for="(link, index) in links.data.value.items"
        :key="index"
        class="qsl-space-y-2 qsl-border-b qsl-py-3 qsl-text-sm"
      >
        <p>
          {{ link.current ? '当前关联' : '历史关联'
          }}<template v-if="link.viewable">
            · {{ cardTypeText(link.type ?? undefined) }} · {{ link.designName
            }}<span v-if="link.deleted"> · 卡片已删除</span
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
          <template v-if="link.current && instance.permissions.p03Manage && !activeMove">
            <VButton :disabled="disabled || busy || dirty" @click="beginUnlink(link)"
              >解除关联</VButton
            >
            <VButton :disabled="disabled || softDeleted || busy || dirty" @click="beginMove(link)"
              >迁移卡片</VButton
            >
          </template>
        </template>
      </div>
    </template>
    <div v-if="unlinkSource" class="qsl-mt-3 qsl-space-y-2 qsl-text-sm">
      <p>解除关联：{{ unlinkSource.designName }} · {{ unlinkSource.cardId }}</p>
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
        @click="unlink(unlinkSource)"
        >{{ pending ? '重试原解除请求' : '确认解除当前关联' }}</VButton
      >
      <VButton :disabled="busy || !!pending" @click="cancelUnlink">取消</VButton>
    </div>
  </VCard>
  <ReceivedCardLinkEditor
    v-if="available && !softDeleted && !unlinkSource && instance.permissions.p03Operate"
    :key="moveSource?.cardId ?? 'link'"
    :instance="instance"
    :received-id="receivedId"
    :disabled="disabled || unlinking || matchingBusy || resumingMove"
    :matched-candidates="matching.data.value?.candidates"
    :move-source="moveSource"
    @changed="changed"
    @busy="editorBusy = $event"
    @dirty="editorDirty = $event"
    @cancel="moveSource = undefined"
    @access-denied="emit('access-denied', $event)"
  />
</template>
