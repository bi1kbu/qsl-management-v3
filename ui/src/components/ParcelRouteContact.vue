<script setup lang="ts">
import { Dialog, VAlert, VCard } from '@halo-dev/components'
import { computed, ref } from 'vue'
import type { Card } from '../card-api'
import type { Bureau } from '../bureau-api'
import type { ParcelRoute, PostalContact } from '../parcel-api'
import type { RequestFailure } from '../api'
import { parcelCardHints } from '../parcel-form'
import ParcelBureauPicker from './ParcelBureauPicker.vue'
import ParcelAddressPicker from './ParcelAddressPicker.vue'
import PostalContactFields from './PostalContactFields.vue'
const props = defineProps<{
  disabled: boolean
  groups: { key: string; recipientCallsign: string; cards?: Card[] }[]
}>()
const route = defineModel<ParcelRoute>('route', { required: true })
const contact = defineModel<PostalContact>('contact', { required: true })
const bureau = defineModel<{ id: string; version: number; name: string }>('bureau')
const emit = defineEmits<{ busy: [value: boolean]; 'access-denied': [failure: RequestFailure] }>()
const addressGroup = ref('')
const source = computed(() => props.groups.find((group) => group.key === addressGroup.value))
const candidates = computed(() =>
  props.groups.flatMap((group) =>
    (group.cards || []).flatMap((card) =>
      parcelCardHints(card).addressCandidates.map((candidate) => ({
        ...candidate,
        cardId: card.cardId,
      })),
    ),
  ),
)
function selected(value: Bureau, next: PostalContact) {
  bureau.value = { id: value.id, version: value.version, name: value.name }
  contact.value = next
}
function chooseAddress(address: string) {
  if (props.disabled) return
  const apply = () => {
    contact.value = { ...contact.value, address }
  }
  if (contact.value.address && contact.value.address !== address)
    Dialog.warning({
      title: '替换本次物理通信地址？',
      description: '将采用所选卡面ADDRESS候选，只替换通信地址，其余收件字段保留，请继续核对。',
      confirmText: '采用此地址',
      cancelText: '保留输入',
      showCancel: true,
      onConfirm: apply,
    })
  else apply()
}
</script>
<template>
  <VCard title="物理包裹路线与共同收件快照">
    <p class="qsl-mb-3 qsl-text-xs qsl-text-gray-500">
      一个物理包裹保存一份实际收件地址，各最终收卡组分别保存邮箱。选择或更正本次快照不回写卡面、共享档案或卡片局名录。
    </p>
    <FormKit
      v-model="route"
      type="select"
      label="本次路线 *"
      :options="[
        { label: '个人直邮', value: 'DIRECT' },
        { label: '卡片局中转', value: 'BUREAU' },
      ]"
      :disabled="disabled"
      :delay="0"
    />
    <template v-if="route === 'BUREAU'"
      ><p v-if="bureau" class="qsl-mb-3 qsl-text-sm">
        本次卡片局：{{ bureau.name }}（已选版本 {{ bureau.version }}）
      </p>
      <VAlert
        v-else
        type="info"
        :closable="false"
        title="请明确选择正式卡片局"
        description="选用名录后允许修改下方本次中转快照；不会回写正式名录。" /><ParcelBureauPicker
        :disabled="disabled"
        @selected="selected"
        @access-denied="emit('access-denied', $event)"
    /></template>
    <template v-else>
      <FormKit
        v-model="addressGroup"
        type="select"
        label="从哪个最终收卡主体查询共享地址（选填）"
        placeholder="请选择确认组"
        :options="
          groups
            .filter((group) => group.recipientCallsign.trim())
            .map((group) => ({ label: group.recipientCallsign, value: group.key }))
        "
        :disabled="disabled"
        :delay="0"
      />
      <ParcelAddressPicker
        v-if="source"
        v-model="contact"
        :card-id="source.key"
        :recipient-callsign="source.recipientCallsign"
        :disabled="disabled"
        @busy="emit('busy', $event)"
        @access-denied="emit('access-denied', $event)"
      />
      <div
        v-for="(candidate, index) in candidates"
        :key="index"
        class="qsl-my-2 qsl-space-y-1 qsl-text-sm"
      >
        <p class="qsl-whitespace-pre-wrap">卡面地址候选：{{ candidate.address }}</p>
        <p class="qsl-break-all qsl-text-xs qsl-text-gray-500">
          卡片 {{ candidate.cardId }} · QSO {{ candidate.qsoIds.join('、') }}
        </p>
        <button
          type="button"
          class="qsl-underline"
          :disabled="disabled"
          @click="chooseAddress(candidate.address)"
        >
          明确采用此地址
        </button>
      </div>
    </template>
    <PostalContactFields v-model="contact" :disabled="disabled" :show-email="false" />
  </VCard>
</template>
