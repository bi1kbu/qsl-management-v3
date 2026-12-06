<script setup lang="ts">
import { VAlert, VButton, VCard } from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import type { CallsignInstance, RequestFailure } from '../api'
import type { CardDesign, DesignInventory } from '../card-api'
import type { EyeballKind } from '../eyeball-api'
import type { EyeballReplyDraft } from '../received-card-api'
import {
  emptyEyeballFields,
  eyeballCardType,
  eyeballFormErrors,
  eyeballOccasionErrors,
} from '../eyeball-form'
import EyeballFieldsForm from './EyeballFieldsForm.vue'
import LiveUtcFieldsSwitch from './LiveUtcFieldsSwitch.vue'
import ReplyInventorySelector from './ReplyInventorySelector.vue'
import { useLiveUtcFields } from '../use-live-utc-fields'

const props = defineProps<{
  instance: CallsignInstance
  disabled: boolean
  frozen: boolean
  saving: boolean
}>()
const emit = defineEmits<{
  submit: [value: EyeballReplyDraft]
  dirty: [value: boolean]
  'access-denied': [failure: RequestFailure]
}>()
const kind = ref<EyeballKind>('ONLINE')
const fields = ref(emptyEyeballFields())
const occasion = ref('')
const reason = ref('')
const design = ref<CardDesign>()
const inventory = ref<DesignInventory>()
const error = ref('')
const locked = computed(() => props.disabled || props.frozen || props.saving)
const liveTime = useLiveUtcFields(
  () => ({ date: fields.value.exchangeDate, time: fields.value.exchangeTime }),
  (date, time) => Object.assign(fields.value, { exchangeDate: date, exchangeTime: time }),
  () => !locked.value,
)
function submit() {
  if (props.frozen) return
  if (
    locked.value ||
    !design.value ||
    !inventory.value ||
    inventory.value.anomaly ||
    inventory.value.creatable < 1
  )
    return
  liveTime.update()
  const errors = [
    ...eyeballFormErrors(fields.value),
    ...eyeballOccasionErrors(kind.value, occasion.value),
  ]
  if (errors.length) {
    error.value = errors.join(' ')
    return
  }
  liveTime.pause()
  error.value = ''
  emit('submit', {
    kind: kind.value,
    fields: { ...fields.value },
    occasion: kind.value === 'OFFLINE' ? occasion.value : null,
    reason: reason.value || null,
    design: design.value,
  })
}
watch(
  () => {
    const { date, time } = liveTime.draftFields()
    return JSON.stringify({
      fields: { ...fields.value, exchangeDate: date, exchangeTime: time },
      occasion: occasion.value,
      reason: reason.value,
      design: design.value,
    })
  },
  () => emit('dirty', true),
)
</script>
<template>
  <VCard title="从此实物直接创建眼球回卡">
    <p class="qsl-mb-3 qsl-text-xs qsl-text-gray-500">
      不创建交换登记、QSO或活动。请按实际交换填写双方呼号及UTC日期时间；收到日期不会自动套用。成功后创建一张卡、占用一张库存并关联此实物。
    </p>
    <VAlert
      v-if="error"
      type="error"
      :closable="false"
      title="请核对回卡资料"
      :description="error"
    />
    <FormKit
      v-model="kind"
      type="select"
      label="办理类型 *"
      :options="[
        { label: '线上眼球', value: 'ONLINE' },
        { label: '线下眼球', value: 'OFFLINE' },
      ]"
      :disabled="locked"
      :delay="0"
    />
    <FormKit
      v-if="kind === 'OFFLINE'"
      v-model="occasion"
      type="text"
      label="实际交换场合名称 *"
      maxlength="200"
      :disabled="locked"
      :delay="0"
    />
    <LiveUtcFieldsSwitch
      :following="liveTime.following.value"
      :paused="liveTime.paused.value"
      :disabled="locked"
      @change="liveTime.setFollowing"
    />
    <EyeballFieldsForm v-model="fields" :disabled="locked" />
    <FormKit
      v-model="reason"
      type="textarea"
      label="差异关联原因"
      help="来物类型或对方呼号与卡片不一致，或有缺项时，须填写原因。"
      maxlength="2000"
      :disabled="locked"
      :delay="0"
    />
    <ReplyInventorySelector
      v-model:design="design"
      v-model:inventory="inventory"
      :callsign-id="instance.callsignId"
      :usage="eyeballCardType(kind)"
      :disabled="locked"
      @access-denied="emit('access-denied', $event)"
    />
    <VButton
      v-if="!frozen"
      type="secondary"
      :loading="saving"
      :disabled="locked || !design || !inventory || inventory.anomaly || inventory.creatable < 1"
      @click="submit"
      >确认创建一张眼球回卡并关联实物</VButton
    >
  </VCard>
</template>
