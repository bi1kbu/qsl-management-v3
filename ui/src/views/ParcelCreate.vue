<script setup lang="ts">
import { VAlert, VButton, VCard, VDescription, VDescriptionItem } from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { writeFailure, type CallsignInstance, type RequestFailure } from '../api'
import { cardApi } from '../card-api'
import { parcelApi, type CreateParcel, type ParcelRoute } from '../parcel-api'
import { emptyPostalContact } from '../parcel-form'
import {
  packingContact,
  packingErrors,
  packingGroups,
  parcelCommandUncertain,
  type PackingGroupDraft,
} from '../parcel-packing'
import { createSubmission } from '../submission'
import { useUnsavedForm } from '../use-unsaved-form'
import ParcelPackingCard from '../components/ParcelPackingCard.vue'
import ParcelCardSelection from '../components/ParcelCardSelection.vue'
import ParcelRouteContact from '../components/ParcelRouteContact.vue'
const props = defineProps<{
  instance?: CallsignInstance
  instances?: CallsignInstance[]
  crossInstance?: boolean
  eyeballOnly?: boolean
}>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const router = useRouter()
const scopeId = computed(() => (props.crossInstance ? undefined : props.instance?.callsignId))
const instances = computed(() => props.instances || (props.instance ? [props.instance] : []))
const canOperate = computed(
  () => props.crossInstance || !!props.instance?.permissions.canContinueCards,
)
const groups = ref<PackingGroupDraft[]>([])
const contact = ref(emptyPostalContact())
const postalRoute = ref<ParcelRoute>('DIRECT')
const bureau = ref<{ id: string; version: number; name: string }>()
const reviewing = ref(false)
const saving = ref(false)
const checking = ref(false)
const addressChecking = ref(false)
const saved = ref(false)
const error = ref('')
const pending = ref<CreateParcel>()
const uncertain = ref(false)
const selection = ref<InstanceType<typeof ParcelCardSelection>>()
const submission = createSubmission()
const body = computed(() => ({
  ...packingContact(
    postalRoute.value,
    contact.value,
    bureau.value?.id || null,
    bureau.value?.version ?? null,
  ),
  groups: packingGroups(groups.value),
}))
const baseline = JSON.stringify(body.value)
const busy = computed(() => saving.value || checking.value || addressChecking.value)
const dirty = computed(
  () => !saved.value && (!!pending.value || JSON.stringify(body.value) !== baseline),
)
const locked = computed(() => busy.value || !!pending.value || !canOperate.value)
useUnsavedForm(dirty, busy)
watch([selection, () => route.query.cardId], async () => {
  const id = route.query.cardId
  const source =
    scopeId.value || (typeof route.query.callsignId === 'string' ? route.query.callsignId : '')
  if (selection.value && typeof id === 'string' && source && !pending.value)
    await selection.value.addRequested(source, id)
})
function review() {
  const errors = packingErrors(groups.value, body.value)
  if (errors.length) {
    error.value = errors.join(' ')
    return
  }
  error.value = ''
  reviewing.value = true
}
async function refreshCards() {
  if (locked.value) return
  checking.value = true
  try {
    groups.value = await Promise.all(
      groups.value.map(async (group) => ({
        ...group,
        cards: await Promise.all(
          group.cards.map(async (card) => {
            const [latest, delivery] = await Promise.all([
              cardApi.card(group.callsignId, card.cardId),
              parcelApi.forCard(group.callsignId, card.cardId),
            ])
            return { ...latest, packingRecipientCallsign: delivery.recipientCallsign }
          }),
        ),
      })),
    )
    error.value = '已重新读取卡片资料，请核对各组的收卡呼号、卡片和寄送资料后再提交。'
  } catch (cause) {
    const failure = writeFailure(cause)
    error.value = failure.message
    if (failure.forbidden) emit('access-denied', failure)
  } finally {
    checking.value = false
  }
}
function accessDenied(failure: RequestFailure) {
  if (pending.value) error.value = failure.message
  else emit('access-denied', failure)
}
async function save() {
  if (busy.value || !canOperate.value) return
  if (!pending.value) {
    const errors = packingErrors(groups.value, body.value)
    if (errors.length) {
      error.value = errors.join(' ')
      return
    }
    const value = structuredClone(body.value)
    pending.value = { ...value, requestId: submission.forBody(value) }
  }
  saving.value = true
  error.value = ''
  try {
    const parcel = await parcelApi.create(scopeId.value, pending.value)
    saved.value = true
    saving.value = false
    await router.push({
      name: props.crossInstance
        ? 'QslCrossParcelDetail'
        : props.eyeballOnly
          ? 'QslEyeballParcelDetail'
          : 'QslParcelDetail',
      params: { parcelId: parcel.parcelId },
      query: scopeId.value ? { callsignId: scopeId.value } : {},
    })
  } catch (cause) {
    const failure = writeFailure(cause)
    error.value = failure.message
    uncertain.value = parcelCommandUncertain(uncertain.value, failure.status)
    if (!uncertain.value) {
      pending.value = undefined
      submission.reset()
    }
    if (failure.forbidden && !uncertain.value) emit('access-denied', failure)
  } finally {
    saving.value = false
  }
}
</script>
<template>
  <div class="qsl-space-y-4">
    <VAlert
      v-if="!canOperate"
      type="info"
      :closable="false"
      title="当前没有打包操作权限"
      description="可以在包裹投递中查看有权访问的寄送记录。"
    />
    <VAlert
      v-if="error"
      type="error"
      :closable="false"
      title="请核对包裹内容和保存结果"
      :description="error"
    />
    <VAlert
      v-if="pending"
      type="warning"
      :closable="false"
      title="打包结果尚未确认"
      description="已保留本次选择的卡片、收卡组和寄送资料。请恢复后核对原提交结果，以免重复打包。"
    />
    <template v-if="!reviewing">
      <ParcelCardSelection
        ref="selection"
        v-model="groups"
        :instances="instances"
        :scope-id="scopeId"
        :eyeball-only="eyeballOnly"
        :disabled="locked"
        @busy="checking = $event"
        @access-denied="accessDenied"
      />
      <ParcelRouteContact
        v-model:route="postalRoute"
        v-model:contact="contact"
        v-model:bureau="bureau"
        :groups="groups"
        :disabled="locked"
        @busy="addressChecking = $event"
        @access-denied="accessDenied"
      />
      <VButton type="secondary" :disabled="locked" @click="review">核对完整包裹内容</VButton>
    </template>
    <template v-else>
      <VCard title="本次包裹寄送资料"
        ><VDescription
          ><VDescriptionItem
            label="路线"
            :content="
              postalRoute === 'DIRECT' ? '个人直邮' : `卡片局中转 · ${bureau?.name || '未选择'}`
            " /><VDescriptionItem label="收件人" :content="contact.recipient" /><VDescriptionItem
            label="行政区"
            :content="contact.addressLine1 || '未填写'" /><VDescriptionItem
            label="详细地址"
            :content="contact.addressLine2" /><VDescriptionItem
            label="国家/地区"
            :content="contact.country || '未填写'" /><VDescriptionItem
            label="邮编"
            :content="contact.postalCode || '未填写'" /><VDescriptionItem
            label="电话"
            :content="contact.phone || '未填写'" /></VDescription
      ></VCard>
      <VCard
        v-for="group in groups.filter((group) => group.cards.length)"
        :key="group.key"
        :title="`最终收卡组 · ${group.recipientCallsign}`"
        ><p class="qsl-text-sm">
          来源：{{
            instances.find((instance) => instance.callsignId === group.callsignId)?.callsign ||
            group.callsignId
          }}
          · {{ group.callsignId }}
        </p>
        <p class="qsl-my-2 qsl-text-sm">
          本组邮箱：{{ group.email || '未填写（不影响投递和确认）' }}
        </p>
        <ParcelPackingCard v-for="card in group.cards" :key="card.cardId" :card="card"
      /></VCard>
      <p class="qsl-text-xs qsl-text-gray-500">
        保存后，最终收卡人的主呼号将固定。若选错，请退回卡片，释放原卡并更正来源资料后重新建卡。打包不会再次占用库存。
      </p>
      <div class="qsl-flex qsl-flex-wrap qsl-gap-3">
        <VButton :disabled="locked" @click="reviewing = false">返回修改本次选择</VButton
        ><VButton :disabled="locked" @click="refreshCards">刷新所选卡片资料</VButton
        ><VButton
          type="secondary"
          :loading="saving"
          :disabled="busy || !canOperate"
          @click="save"
          >{{ pending ? '重试原打包请求' : '确认创建物理包裹' }}</VButton
        >
      </div>
    </template>
    <VButton
      :disabled="busy"
      :route="{
        name: crossInstance ? 'QslCrossParcels' : 'QslParcels',
        query: scopeId ? { callsignId: scopeId } : {},
      }"
      >查看包裹投递</VButton
    >
  </div>
</template>
