<script setup lang="ts">
import { Toast, VAlert, VButton, VCard, VModal } from '@halo-dev/components'
import { computed, nextTick, ref, watch } from 'vue'
import { writeFailure, type CallsignInstance, type RequestFailure } from '../api'
import { cardApi, type CardActions } from '../card-api'
import { parcelApi, type ParcelSummary } from '../parcel-api'
import { parcelCommandUncertain } from '../parcel-packing'
import { createSubmission } from '../submission'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'
import RequestState from './RequestState.vue'

const props = defineProps<{
  instance?: CallsignInstance
  crossInstance?: boolean
  parcel: ParcelSummary
  disabled: boolean
}>()
const emit = defineEmits<{
  refresh: [failure?: RequestFailure]
  busy: [value: boolean]
  'access-denied': [failure: RequestFailure]
}>()
type Choice =
  | { kind: 'remove' | 'recall'; cardId: string; cardVersion: number }
  | { kind: 'cancel'; recallId: string; cardId: string }
type Command =
  | {
      kind: 'remove' | 'recall'
      requestId: string
      version: number
      cardId: string
      cardVersion: number
      note: string | null
    }
  | { kind: 'cancel'; requestId: string; version: number; recallId: string; reason: string }
const actions = useScopedRequest<CardActions[]>()
const selected = ref<Choice>()
const visible = ref(false)
const saving = ref(false)
const error = ref('')
const note = ref('')
const pending = ref<Command>()
const uncertain = ref(false)
const submission = createSubmission()
const scope = computed(() => (props.crossInstance ? undefined : props.instance?.callsignId))
const title = computed(() =>
  selected.value?.kind === 'cancel'
    ? '撤销错误取回登记'
    : selected.value?.kind === 'recall'
      ? '登记已实际取回'
      : '移出待寄',
)
const cardRefs = computed(() =>
  props.parcel.groups.flatMap((group) =>
    group.cardIds.map((cardId) => ({ cardId, callsignId: group.callsignId })),
  ),
)
const load = () =>
  pending.value || !props.parcel.canManage
    ? undefined
    : actions.run(() =>
        Promise.all(cardRefs.value.map((card) => cardApi.actions(card.callsignId, card.cardId))),
      )
const candidates = computed(() =>
  props.parcel.canManage
    ? (actions.data.value ?? []).filter(
        (card) =>
          card.parcelId === props.parcel.parcelId &&
          card.allowed.some(
            (action) => action === 'REMOVE_FROM_PARCEL' || action === 'RECALL_CARD',
          ),
      )
    : [],
)
const cancellations = computed(() =>
  props.parcel.canCancelRecall ? props.parcel.recalls.filter((item) => !item.cancellation) : [],
)
watch(() => [props.parcel.parcelId, props.parcel.version], load, { immediate: true })
watch(actions.failure, (failure) => {
  if (failure?.forbidden) emit('access-denied', failure)
})
useUnsavedForm(
  computed(() => !!pending.value || (visible.value && !!note.value)),
  saving,
)

function open(choice: Choice) {
  if (props.disabled || saving.value || pending.value) return
  selected.value = choice
  note.value = ''
  visible.value = true
}
async function run() {
  const choice = selected.value
  if (
    !choice ||
    saving.value ||
    (props.disabled && !pending.value) ||
    props.parcel.auditPending ||
    (choice.kind === 'cancel' && !note.value.trim())
  )
    return
  saving.value = true
  emit('busy', true)
  error.value = ''
  let failure: RequestFailure | undefined
  try {
    if (!pending.value) {
      const body =
        choice.kind === 'cancel'
          ? {
              kind: choice.kind,
              version: props.parcel.version,
              recallId: choice.recallId,
              reason: note.value,
            }
          : { ...choice, version: props.parcel.version, note: note.value.trim() || null }
      pending.value = {
        ...body,
        requestId: submission.forBody({ parcelId: props.parcel.parcelId, ...body }),
      }
    }
    const command = pending.value
    if (command.kind === 'remove') {
      const { requestId, version, cardId, cardVersion } = command
      await parcelApi.removeCard(scope.value, props.parcel.parcelId, {
        requestId,
        version,
        cardId,
        cardVersion,
      })
    } else if (command.kind === 'recall') {
      const { requestId, version, cardId, cardVersion, note } = command
      await parcelApi.recallCard(scope.value, props.parcel.parcelId, {
        requestId,
        version,
        cardId,
        cardVersion,
        note,
      })
    } else if (command.kind === 'cancel') {
      const { requestId, version, recallId, reason } = command
      await parcelApi.cancelRecall(scope.value, props.parcel.parcelId, {
        requestId,
        version,
        recallId,
        reason,
      })
    }
    pending.value = undefined
    uncertain.value = false
    submission.reset()
    Toast.success(`${title.value}已保存。`)
  } catch (cause) {
    failure = writeFailure(cause)
    error.value = failure.message
    uncertain.value = parcelCommandUncertain(uncertain.value, failure.status)
    if (!uncertain.value) {
      pending.value = undefined
      submission.reset()
    }
  } finally {
    if (!uncertain.value) {
      visible.value = false
      await nextTick()
      selected.value = undefined
      if (failure?.forbidden) emit('access-denied', failure)
      else emit('refresh', failure)
    }
    saving.value = false
    emit('busy', !!pending.value)
  }
}
</script>

<template>
  <div>
    <VCard v-if="parcel.canManage || parcel.canCancelRecall || error" title="实物移出与取回">
      <RequestState
        :loading="actions.loading.value"
        :failure="actions.failure.value"
        @retry="load"
      />
      <VAlert
        v-if="error"
        :closable="false"
        type="error"
        title="请核对实际操作结果"
        :description="error"
      />
      <p
        v-if="!candidates.length && !cancellations.length && !actions.loading.value"
        class="qsl-text-sm qsl-text-gray-600"
      >
        当前没有可办理的实物操作。
      </p>
      <div
        v-for="card in candidates"
        :key="card.cardId"
        class="qsl-mt-3 qsl-flex qsl-flex-wrap qsl-items-center qsl-gap-3"
      >
        <span class="qsl-break-all qsl-text-sm">{{ card.cardId }}</span>
        <VButton
          :type="card.allowed.includes('RECALL_CARD') ? 'default' : 'danger'"
          :disabled="disabled || saving || parcel.auditPending || !!pending"
          @click="
            open({
              kind: card.allowed.includes('RECALL_CARD') ? 'recall' : 'remove',
              cardId: card.cardId,
              cardVersion: card.version,
            })
          "
          >{{ card.allowed.includes('RECALL_CARD') ? '登记已实际取回' : '移出待寄' }}</VButton
        >
      </div>
      <div
        v-for="recall in cancellations"
        :key="recall.requestId"
        class="qsl-mt-3 qsl-flex qsl-flex-wrap qsl-items-center qsl-gap-3"
      >
        <span class="qsl-break-all qsl-text-sm"
          >{{ recall.cardId }} · {{ recall.at.slice(0, 10) }} 登记取回</span
        >
        <VButton
          type="danger"
          :disabled="disabled || saving || parcel.auditPending || !!pending"
          @click="open({ kind: 'cancel', recallId: recall.requestId, cardId: recall.cardId })"
          >撤销错误登记</VButton
        >
      </div>
    </VCard>
    <VModal
      v-model:visible="visible"
      :title="title"
      :width="580"
      :mount-to-body="true"
      :layer-closable="false"
    >
      <!-- Halo滚动容器会移动直接子节点，动态内容保留在同一个根节点内。 -->
      <div>
        <p class="qsl-mb-3 qsl-break-all qsl-text-sm">卡片：{{ selected?.cardId }}</p>
        <p class="qsl-mb-3 qsl-text-sm qsl-text-gray-700">
          {{
            selected?.kind === 'recall'
              ? '请确认原实物已实际回到手中。本操作不改卡面、不扣库存，只记录UTC录入日期和备注；旧寄送与确认历史保留。'
              : selected?.kind === 'cancel'
                ? '仅可更正从未再次入包、未作废的错误登记；系统会重新核对。原登记及撤销原因保留，不删除历史。'
                : '从尚未投递的包裹移出，卡片保持已制卡且内容冻结，可加入其他包裹。包裹退空后结束；需要更正实物请另行作废。'
          }}
        </p>
        <FormKit
          v-if="selected?.kind !== 'remove'"
          v-model="note"
          type="textarea"
          :label="selected?.kind === 'cancel' ? '撤销原因（必填）' : '原因／备注（选填）'"
          :disabled="saving || !!pending"
        />
        <VAlert
          v-if="uncertain"
          :closable="false"
          type="warning"
          title="操作结果待核对"
          description="保留原请求，重试不会重复登记。也可刷新页面，查询已持久保存的实际结果及待补审计。"
        />
      </div>
      <template #footer>
        <div class="qsl-flex qsl-gap-3">
          <VButton
            :type="selected?.kind === 'recall' ? 'default' : 'danger'"
            :loading="saving"
            :disabled="
              (disabled && !pending) || saving || (selected?.kind === 'cancel' && !note.trim())
            "
            @click="run"
            >{{ pending ? '重试原请求' : `确认${title}` }}</VButton
          >
          <VButton :disabled="saving" @click="visible = false">关闭</VButton>
        </div>
      </template>
    </VModal>
    <VButton v-if="pending && !visible" class="qsl-mt-3" :disabled="saving" @click="visible = true"
      >继续核对原操作</VButton
    >
  </div>
</template>
