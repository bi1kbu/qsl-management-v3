<script setup lang="ts">
import {
  Toast,
  VAlert,
  VButton,
  VCard,
  VDescription,
  VDescriptionItem,
  VModal,
} from '@halo-dev/components'
import { computed, onScopeDispose, ref, watch } from 'vue'
import { writeFailure, type CallsignInstance, type RequestFailure } from '../api'
import { cardApi, type Card, type CardActions } from '../card-api'
import { cardActionVisible } from '../card-presentation'
import { handoverStatusText, handoverTimeErrors } from '../handover-form'
import { displayInstant, displayQsoTime, displayTimeText } from '../time-display'
import { useTimeDisplay } from '../use-time-display'
import { useLiveUtcFields } from '../use-live-utc-fields'
import ClockTimePicker from './ClockTimePicker.vue'
import LiveUtcFieldsSwitch from './LiveUtcFieldsSwitch.vue'
const props = defineProps<{
  instance: CallsignInstance
  card: Card
  actions: CardActions | undefined
  disabled: boolean
}>()
const emit = defineEmits<{
  refresh: [failure?: RequestFailure]
  busy: [value: boolean]
  dirty: [value: boolean]
  'access-denied': [failure: RequestFailure]
}>()
const choices = [
  {
    action: 'MARK_HANDOVER_UNKNOWN',
    status: 'UNKNOWN',
    label: '面交状态标为未知',
    description:
      '请仅在无法确定这张卡是否面交时使用。状态未知会暂停内容编辑、退回和释放；须先核实为未面交或已面交。',
  },
  {
    action: 'VERIFY_NOT_HANDED_OVER',
    status: 'NOT_HANDED_OVER',
    label: '核实为未面交',
    description: '请依据实际情况核实这张卡尚未交付。核实后可按当前制作阶段继续编辑、退回或释放。',
  },
  {
    action: 'CONFIRM_HANDOVER',
    status: 'HANDED_OVER',
    label: '确认已面交',
    description:
      '只确认本页这一张卡的实际面交。确认后不能撤销，也不能更正面交时间、编辑卡面、退回或释放；独立说明与软删除仍可按权限办理。',
  },
] as const
const selected = ref<(typeof choices)[number]>()
const date = ref('')
const time = ref('')
const saving = ref(false)
const error = ref('')
const blocked = ref(false)
const liveTime = useLiveUtcFields(
  () => ({ date: date.value, time: time.value }),
  (today, now) => {
    date.value = today
    time.value = now
  },
  () =>
    selected.value?.status === 'HANDED_OVER' && !props.disabled && !saving.value && !blocked.value,
)
const { timeZone } = useTimeDisplay()
const visibleChoices = computed(() =>
  props.card.handover
    ? choices.filter((choice) =>
        cardActionVisible(
          props.instance.permissions,
          props.actions,
          choice.action,
          props.card.version,
        ),
      )
    : [],
)
watch(selected, (value) => emit('dirty', !!value))
onScopeDispose(() => {
  emit('dirty', false)
  emit('busy', false)
})
watch(
  () => props.card.version,
  () => {
    if (!saving.value) {
      selected.value = undefined
      blocked.value = false
      error.value = ''
    }
  },
)
function open(choice: (typeof choices)[number]) {
  if (props.disabled || blocked.value || saving.value) return
  selected.value = choice
  date.value = props.card.eyeball?.fields.exchangeDate || ''
  time.value = props.card.eyeball?.fields.exchangeTime || ''
  error.value = ''
  liveTime.reset()
}
async function save() {
  const choice = selected.value
  if (
    !choice ||
    props.disabled ||
    blocked.value ||
    saving.value ||
    !cardActionVisible(props.instance.permissions, props.actions, choice.action, props.card.version)
  )
    return
  liveTime.update()
  const errors = handoverTimeErrors(choice.status, date.value, time.value)
  if (errors.length) {
    error.value = errors.join(' ')
    return
  }
  liveTime.pause()
  saving.value = true
  emit('busy', true)
  error.value = ''
  let failure: RequestFailure | undefined
  try {
    await cardApi.handover(props.instance.callsignId, props.card.cardId, {
      version: props.card.version,
      status: choice.status,
      date: choice.status === 'HANDED_OVER' ? date.value : null,
      time: choice.status === 'HANDED_OVER' ? time.value : null,
    })
    selected.value = undefined
    Toast.success('面交事实已保存。')
  } catch (cause) {
    failure = writeFailure(cause)
    error.value = `${failure.message} 当前输入已保留，请先保留需要核对的内容，再关闭并重新读取实际卡片。`
    blocked.value = true
    if (failure.forbidden) emit('access-denied', failure)
  } finally {
    saving.value = false
    emit('busy', false)
    emit('refresh', failure)
  }
}
</script>
<template>
  <VCard title="这张卡的面交事实">
    <template v-if="card.handover">
      <VDescription>
        <VDescriptionItem label="面交状态" :content="handoverStatusText(card.handover.status)" />
        <VDescriptionItem
          v-if="card.handover.status === 'HANDED_OVER'"
          label="实际面交时间"
          :content="
            displayTimeText(displayQsoTime(card.handover.date, card.handover.time, timeZone))
          "
        />
        <VDescriptionItem label="最近状态登记人" :content="card.handover.actor" />
        <VDescriptionItem
          label="最近状态登记时间"
          :content="displayTimeText(displayInstant(card.handover.at, timeZone))"
        />
      </VDescription>
      <VAlert
        v-if="card.handover.status === 'HANDED_OVER'"
        type="info"
        :closable="false"
        title="已完成面交"
        description="此卡不能撤销面交、更正实际面交时间、编辑卡面、退回或释放；可按权限补充独立说明或软删除。"
      />
      <VAlert
        v-else-if="card.handover.status === 'UNKNOWN'"
        type="warning"
        :closable="false"
        title="请先核实这张卡的交付事实"
        description="内容编辑、退回及释放暂停。可以记录真实制作完成情况；只有已制卡后才能确认已面交。"
      />
      <p v-else class="qsl-mt-3 qsl-text-xs qsl-text-gray-500">
        线下卡只办理面交，不进入包裹。请先完成实际制卡，再确认本张已面交。
      </p>
      <div class="qsl-mt-3 qsl-flex qsl-flex-wrap qsl-gap-2">
        <VButton
          v-for="choice in visibleChoices"
          :key="choice.action"
          :disabled="disabled || saving || blocked"
          @click="open(choice)"
          >{{ choice.label }}</VButton
        >
      </div>
    </template>
    <VAlert
      v-else
      type="warning"
      :closable="false"
      title="未读到面交状态"
      description="请重新读取实际卡片后再核对。"
    />
  </VCard>
  <VModal
    v-if="selected"
    :title="selected.label"
    :width="560"
    :mount-to-body="true"
    :layer-closable="false"
    @close="!saving && (selected = undefined)"
  >
    <div class="qsl-space-y-3">
      <p class="qsl-break-all qsl-text-xs qsl-text-gray-500">{{ card.cardId }}</p>
      <p class="qsl-text-sm">{{ selected.description }}</p>
      <VAlert
        v-if="error"
        type="error"
        :closable="false"
        title="请核对实际结果"
        :description="error"
      />
      <template v-if="selected.status === 'HANDED_OVER'">
        <LiveUtcFieldsSwitch
          :following="liveTime.following.value"
          :paused="liveTime.paused.value"
          :disabled="disabled || saving || blocked"
          @change="liveTime.setFollowing"
        />
        <FormKit
          v-model="date"
          type="date"
          label="实际面交日期（UTC）*"
          :disabled="saving || blocked"
          :delay="0"
        />
        <ClockTimePicker
          v-model="time"
          label="实际面交时间（UTC）*"
          help="请核对实际面交时刻。关闭实时填入时，打开表单默认带入卡面交换时间。"
          :disabled="saving || blocked"
          required
        />
      </template>
    </div>
    <template #footer
      ><div class="qsl-flex qsl-gap-3">
        <VButton
          type="secondary"
          :loading="saving"
          :disabled="disabled || saving || blocked"
          @click="save"
          >保存{{ selected.label }}</VButton
        ><VButton :disabled="saving" @click="selected = undefined">{{
          blocked ? '关闭并保留核对' : '取消'
        }}</VButton>
      </div></template
    >
  </VModal>
</template>
