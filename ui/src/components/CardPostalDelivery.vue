<script setup lang="ts">
import {
  Toast,
  VAlert,
  VButton,
  VDescription,
  VDescriptionItem,
  VModal,
} from '@halo-dev/components'
import { computed, nextTick, ref } from 'vue'
import { writeFailure, type CallsignInstance, type RequestFailure } from '../api'
import { cardApi, type CardAction, type CardActions, type CardSummary } from '../card-api'
import { cardActionVisible } from '../card-presentation'
import { createSubmission } from '../submission'
import { displayInstant, displayTimeText } from '../time-display'
import { useTimeDisplay } from '../use-time-display'
import { useUnsavedForm } from '../use-unsaved-form'

const props = defineProps<{
  instance: CallsignInstance
  card: CardSummary
  actions: CardActions | undefined
  disabled: boolean
}>()
const emit = defineEmits<{
  refresh: [failure?: RequestFailure]
  busy: [value: boolean]
  'access-denied': [failure: RequestFailure]
}>()
const choices = [
  {
    action: 'CONFIRM_POSTAL_RECEIPT',
    label: '人工确认原次已收到',
    description:
      '请核实对方确已收到原次寄送的这张卡。确认保留录入人和录入时间，不能撤销；后续包裹的收件情况仍单独确认。',
  },
  {
    action: 'RECALL_POSTAL_DELIVERY',
    label: '登记原卡已实际取回',
    description:
      '请确认原实物已经回到手中。登记保留原次寄送事实、卡面和耗用，完成后可正常重新打包。',
  },
  {
    action: 'CANCEL_POSTAL_RECALL',
    label: '撤销错误取回登记',
    description: '仅可更正从未再次入包、未作废或释放的错误登记。原登记与撤销原因保留。',
  },
] satisfies { action: CardAction; label: string; description: string }[]
type Choice = (typeof choices)[number]
type Command = { requestId: string; version: number } & (
  | { action: 'CONFIRM_POSTAL_RECEIPT' }
  | { action: 'RECALL_POSTAL_DELIVERY'; note: string | null }
  | { action: 'CANCEL_POSTAL_RECALL'; recallId: string; reason: string }
)
const selected = ref<Choice>()
const visible = ref(false)
const saving = ref(false)
const note = ref('')
const error = ref('')
const pending = ref<Command>()
const uncertain = ref(false)
const submission = createSubmission()
const { timeZone } = useTimeDisplay()
const showTime = (value: string | null) =>
  value ? displayTimeText(displayInstant(value, timeZone.value)) : '未记录'
const visibleChoices = computed(() =>
  choices.filter((choice) =>
    cardActionVisible(props.instance.permissions, props.actions, choice.action, props.card.version),
  ),
)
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
    (choice.action === 'CANCEL_POSTAL_RECALL' && !note.value.trim())
  )
    return
  if (
    !pending.value &&
    !cardActionVisible(props.instance.permissions, props.actions, choice.action, props.card.version)
  )
    return
  saving.value = true
  emit('busy', true)
  error.value = ''
  let failure: RequestFailure | undefined
  try {
    if (!pending.value) {
      const recall = props.card.postalDelivery?.recalls.find((item) => !item.cancellation)
      const identity = {
        version: props.card.version,
        requestId: submission.forBody({
          cardId: props.card.cardId,
          version: props.card.version,
          action: choice.action,
          note: note.value,
          recallId: recall?.requestId,
        }),
      }
      if (choice.action === 'CONFIRM_POSTAL_RECEIPT') {
        pending.value = { ...identity, action: choice.action }
      } else if (choice.action === 'RECALL_POSTAL_DELIVERY') {
        pending.value = { ...identity, action: choice.action, note: note.value.trim() || null }
      } else {
        if (!recall) return
        pending.value = {
          ...identity,
          action: 'CANCEL_POSTAL_RECALL',
          recallId: recall.requestId,
          reason: note.value,
        }
      }
    }
    const command = pending.value
    const scope = props.instance.callsignId
    const id = props.card.cardId
    if (command.action === 'CONFIRM_POSTAL_RECEIPT') {
      await cardApi.confirmPostalReceipt(scope, id, {
        requestId: command.requestId,
        version: command.version,
      })
    } else if (command.action === 'RECALL_POSTAL_DELIVERY') {
      await cardApi.recallPostalDelivery(scope, id, {
        requestId: command.requestId,
        version: command.version,
        note: command.note,
      })
    } else {
      await cardApi.cancelPostalRecall(scope, id, {
        requestId: command.requestId,
        version: command.version,
        recallId: command.recallId,
        reason: command.reason,
      })
    }
    pending.value = undefined
    uncertain.value = false
    submission.reset()
    Toast.success('原次寄送记录已保存。')
  } catch (cause) {
    failure = writeFailure(cause)
    error.value = failure.message
    // A lost permission must reach the parent even when an earlier write outcome was unknown.
    uncertain.value =
      !failure.forbidden &&
      (uncertain.value || failure.status === undefined || failure.status >= 500)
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
  <div v-if="card.postalDelivery" class="qsl-mt-4 qsl-border-t qsl-pt-3">
    <p class="qsl-mb-3 qsl-text-sm qsl-font-medium">原次邮寄记录（包裹资料未记录）</p>
    <VDescription>
      <VDescriptionItem label="寄出时间" :content="showTime(card.postalDelivery.dispatchedAt)" />
      <VDescriptionItem
        label="原次收件"
        :content="card.postalDelivery.receipt ? '已确认收到' : '尚未确认收到'"
      />
      <template v-if="card.postalDelivery.receipt">
        <VDescriptionItem label="确认人" :content="card.postalDelivery.receipt.actor ?? '未记录'" />
        <VDescriptionItem
          label="确认录入时间"
          :content="showTime(card.postalDelivery.receipt.at)"
        />
      </template>
    </VDescription>
    <ul v-if="card.postalDelivery.recalls.length" class="qsl-mt-3 qsl-space-y-2 qsl-text-sm">
      <li v-for="recall in card.postalDelivery.recalls" :key="recall.requestId">
        <p>已登记取回 · {{ recall.actor }} · {{ showTime(recall.at) }}</p>
        <p v-if="recall.note" class="qsl-whitespace-pre-wrap">{{ recall.note }}</p>
        <p v-if="recall.cancellation" class="qsl-whitespace-pre-wrap">
          已撤销 · {{ recall.cancellation.actor }} · {{ showTime(recall.cancellation.at) }} ·
          {{ recall.cancellation.reason }}
        </p>
      </li>
    </ul>
    <VAlert
      v-if="error"
      class="qsl-mt-3"
      :closable="false"
      type="error"
      title="请核对实际操作结果"
      :description="error"
    />
    <div class="qsl-mt-3 qsl-flex qsl-flex-wrap qsl-gap-2">
      <VButton
        v-for="choice in visibleChoices"
        :key="choice.action"
        :type="choice.action === 'CANCEL_POSTAL_RECALL' ? 'danger' : 'default'"
        :disabled="disabled || saving || !!pending"
        @click="open(choice)"
        >{{ choice.label }}</VButton
      >
      <VButton v-if="pending && !visible" :disabled="saving" @click="visible = true"
        >继续核对原操作</VButton
      >
    </div>
    <VModal
      v-model:visible="visible"
      :title="selected?.label || '原次寄送办理'"
      :width="560"
      :mount-to-body="true"
      :layer-closable="false"
    >
      <div>
        <p class="qsl-mb-3 qsl-text-sm">{{ selected?.description }}</p>
        <FormKit
          v-if="selected?.action !== 'CONFIRM_POSTAL_RECEIPT'"
          v-model="note"
          type="textarea"
          :label="
            selected?.action === 'CANCEL_POSTAL_RECALL' ? '撤销原因（必填）' : '取回备注（选填）'
          "
          :disabled="saving || !!pending"
        />
        <VAlert
          v-if="uncertain"
          :closable="false"
          type="warning"
          title="操作结果待核对"
          description="保留原请求，重试不会重复登记。也可刷新页面核对已保存记录及待补审计。"
        />
      </div>
      <template #footer>
        <div class="qsl-flex qsl-gap-3">
          <VButton
            :type="selected?.action === 'CANCEL_POSTAL_RECALL' ? 'danger' : 'default'"
            :loading="saving"
            :disabled="
              saving ||
              (disabled && !pending) ||
              (selected?.action === 'CANCEL_POSTAL_RECALL' && !note.trim())
            "
            @click="run"
            >{{ pending ? '重试原请求' : '确认保存' }}</VButton
          >
          <VButton :disabled="saving" @click="visible = false">关闭</VButton>
        </div>
      </template>
    </VModal>
  </div>
</template>
