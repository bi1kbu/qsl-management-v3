<script setup lang="ts">
import { VAlert, VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, onScopeDispose, ref, shallowRef, watch } from 'vue'
import type { CallsignInstance, RequestFailure } from '../api'
import { cardApi, type CardListItem, type Page } from '../card-api'
import { parcelApi, type ConfirmationGroup } from '../parcel-api'
import { cardActionAllowed, cardTypeText } from '../card-presentation'
import {
  packingFixedRecipient,
  selectPackingCard,
  type PackingCard,
  type PackingGroupDraft,
} from '../parcel-packing'
import { requestFailure } from '../request-failure'
import { useScopedRequest } from '../use-scoped-request'
import ParcelPackingCard from './ParcelPackingCard.vue'
import ParcelEmailPicker from './ParcelEmailPicker.vue'
import RequestState from './RequestState.vue'
import ListPagination from './ListPagination.vue'
const props = defineProps<{
  instances: CallsignInstance[]
  scopeId?: string
  disabled: boolean
  eyeballOnly?: boolean
  existingGroups?: ConfirmationGroup[]
  excludedCardIds?: string[]
}>()
const groups = defineModel<PackingGroupDraft[]>({ required: true })
const emit = defineEmits<{ busy: [value: boolean]; 'access-denied': [failure: RequestFailure] }>()
const scope = ref(props.scopeId || '')
const page = ref(1)
const targetKey = ref('')
const cards = useScopedRequest<Page<CardListItem>>()
const checking = ref(false)
const error = ref('')
const recipientConfirmation = shallowRef<{ card: PackingCard; recipient: string }>()
const locked = computed(() => props.disabled || checking.value)
const selectedIds = computed(
  () =>
    new Set([
      ...groups.value.flatMap((group) => group.cards.map((card) => card.cardId)),
      ...(props.excludedCardIds || []),
    ]),
)
const scopeGroups = computed(() => groups.value.filter((group) => group.callsignId === scope.value))
watch(checking, (value) => emit('busy', value))
let revision = 0
onScopeDispose(() => {
  revision++
  emit('busy', false)
})
function clearRecipientConfirmation() {
  recipientConfirmation.value = undefined
}
const load = () => {
  clearRecipientConfirmation()
  return scope.value
    ? cards.run(() =>
        cardApi.cards(scope.value, page.value, {
          stage: 'MADE',
          released: false,
          delivery: 'UNPACKED',
          eyeballOnly: props.eyeballOnly,
        }),
      )
    : cards.clear()
}
watch([scope, page, () => props.eyeballOnly], load, { immediate: true })
watch(
  [
    scope,
    targetKey,
    () => scopeGroups.value.find((group) => group.key === targetKey.value)?.recipientCallsign,
  ],
  clearRecipientConfirmation,
  { flush: 'sync' },
)
watch(scope, () => {
  page.value = 1
  targetKey.value = scopeGroups.value[0]?.key || ''
  error.value = ''
})
watch(cards.failure, (failure) => {
  if (failure?.forbidden) emit('access-denied', failure)
})
function newGroup() {
  if (locked.value || !scope.value) return
  const group: PackingGroupDraft = {
    key: crypto.randomUUID(),
    callsignId: scope.value,
    recipientCallsign: '',
    email: '',
    cards: [],
  }
  groups.value = [...groups.value, group]
  targetKey.value = group.key
}
function fromExisting(group: ConfirmationGroup) {
  if (locked.value) return
  let draft = groups.value.find((value) => value.key === group.groupId)
  if (!draft) {
    draft = {
      key: group.groupId,
      callsignId: group.callsignId,
      recipientCallsign: group.recipientCallsign,
      email: group.email || '',
      cards: [],
    }
    groups.value = [...groups.value, draft]
  }
  targetKey.value = draft.key
}
async function add(cardId: string) {
  if (locked.value || selectedIds.value.has(cardId)) return
  clearRecipientConfirmation()
  const current = revision
  const source = scope.value
  checking.value = true
  error.value = ''
  try {
    const [card, actions, delivery] = await Promise.all([
      cardApi.card(source, cardId),
      cardApi.actions(source, cardId),
      parcelApi.forCard(source, cardId),
    ])
    if (current !== revision || scope.value !== source) return
    if (props.eyeballOnly && !card.eyeball) {
      error.value = '请选择眼球卡。'
      return
    }
    if (!cardActionAllowed(actions, 'PACK', card.version) || delivery.parcel) {
      error.value = actions.blocking || '所选卡片已入包或当前不可打包，请重新读取并核对。'
      return
    }
    pickCard({
      ...card,
      packingRecipientCallsign: delivery.recipientCallsign,
    })
  } catch (cause) {
    if (current !== revision) return
    const failure = requestFailure(cause)
    error.value = failure.message
    if (failure.forbidden) emit('access-denied', failure)
  } finally {
    if (current === revision) checking.value = false
  }
}
function pickCard(card: PackingCard, confirmedRecipient?: string) {
  const next = selectPackingCard(
    groups.value,
    scope.value,
    targetKey.value,
    card,
    confirmedRecipient,
  )
  if (next.error) {
    error.value = next.error
    return
  }
  if (next.confirmRecipient) {
    recipientConfirmation.value = { card, recipient: next.confirmRecipient }
    return
  }
  groups.value = next.groups
  targetKey.value = next.targetKey
}
function confirmRecipient() {
  const confirmation = recipientConfirmation.value
  clearRecipientConfirmation()
  if (!locked.value && confirmation && !selectedIds.value.has(confirmation.card.cardId)) {
    pickCard(confirmation.card, confirmation.recipient)
  }
}
function removeCard(key: string, id: string) {
  if (!locked.value)
    groups.value = groups.value.map((group) =>
      group.key === key
        ? { ...group, cards: group.cards.filter((card) => card.cardId !== id) }
        : group,
    )
}
function removeGroup(key: string) {
  if (locked.value) return
  const next = groups.value.filter((group) => group.key !== key)
  groups.value = next
  if (targetKey.value === key)
    targetKey.value = next.find((group) => group.callsignId === scope.value)?.key || ''
}
defineExpose({
  addRequested: async (source: string, id: string) => {
    scope.value = source
    await add(id)
  },
})
</script>
<template>
  <VCard title="选择已完成制卡的卡片与最终收卡组">
    <p class="qsl-mb-3 qsl-text-xs qsl-text-gray-500">
      每组使用同一个寄件实例和同一个收件呼号。请核对收件呼号和卡面记录。
    </p>
    <FormKit
      v-if="!scopeId"
      v-model="scope"
      type="select"
      label="查找卡片的来源实例"
      placeholder="请选择来源实例"
      :options="
        instances.map((instance) => ({
          label: `${instance.callsign} · ${instance.callsignId}`,
          value: instance.callsignId,
        }))
      "
      :disabled="locked"
      :delay="0"
    />
    <VAlert
      v-if="error"
      :closable="false"
      type="error"
      title="所选卡片未加入，请核对"
      :description="error"
    />
    <div v-if="recipientConfirmation" class="qsl-space-y-2">
      <VAlert
        type="warning"
        :closable="false"
        title="请核对此卡的收件呼号"
        :description="`此卡的收件呼号未知。请确认应将这张卡寄给 ${recipientConfirmation.recipient}。`"
      />
      <ParcelPackingCard :card="recipientConfirmation.card" />
      <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
        <VButton :disabled="locked" @click="confirmRecipient">确认并选入</VButton>
        <VButton :disabled="locked" @click="clearRecipientConfirmation">取消</VButton>
      </div>
    </div>
    <div v-if="scope" class="qsl-space-y-3">
      <FormKit
        v-model="targetKey"
        type="select"
        label="选入的本次确认组"
        :options="[
          { label: '按首张卡提示新建一组', value: '' },
          ...scopeGroups.map((group) => ({
            label: `${group.recipientCallsign || '待填写收件呼号'} · 已选 ${group.cards.length} 张`,
            value: group.key,
          })),
        ]"
        :disabled="locked"
        :delay="0"
      />
      <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
        <VButton :disabled="locked" @click="newGroup">新建另一接收人组</VButton
        ><VButton
          v-for="group in existingGroups?.filter(
            (group) => group.active && group.callsignId === scope,
          )"
          :key="group.groupId"
          :disabled="locked"
          @click="fromExisting(group)"
          >选入现有组 · {{ group.recipientCallsign }}</VButton
        ><VButton :disabled="locked" @click="load">重新读取可打包卡片</VButton>
      </div>
      <RequestState
        :loading="cards.loading.value || checking"
        :failure="cards.failure.value"
        @retry="load"
      />
      <template v-if="cards.data.value"
        ><VEmpty
          v-if="!cards.data.value.items.length"
          title="没有符合当前筛选的已制卡卡片"
          message="可在卡片详情处理制卡、审计或寄送状态，再重新读取。" />
        <div
          v-for="card in cards.data.value.items"
          :key="card.cardId"
          class="qsl-flex qsl-items-center qsl-justify-between qsl-gap-3 qsl-border-b qsl-py-3 qsl-text-sm"
        >
          <div>
            <p>{{ card.designName }} · {{ cardTypeText(card.type) }}</p>
            <p class="qsl-break-all qsl-text-xs qsl-text-gray-500">{{ card.cardId }}</p>
          </div>
          <VButton :disabled="locked || selectedIds.has(card.cardId)" @click="add(card.cardId)">{{
            selectedIds.has(card.cardId) ? '已选或已在本包' : '核对并选入'
          }}</VButton>
        </div>
        <ListPagination
          :page="page"
          :size="cards.data.value.size"
          :total="cards.data.value.total"
          :disabled="locked"
          @change="page = $event"
      /></template>
    </div>
  </VCard>
  <VCard
    v-for="group in groups"
    :key="group.key"
    :title="`本次确认组 · ${instances.find((instance) => instance.callsignId === group.callsignId)?.callsign || group.callsignId}`"
  >
    <FormKit
      v-model="group.recipientCallsign"
      type="text"
      label="收件呼号 *"
      :help="
        packingFixedRecipient(group)
          ? '本组使用已核对的收件呼号。曾打包的卡片沿用首次打包时确定的收件呼号。'
          : '请核对卡面后填写收件呼号。'
      "
      maxlength="64"
      :readonly="!!packingFixedRecipient(group)"
      :disabled="locked || !!existingGroups?.some((existing) => existing.groupId === group.key)"
      :delay="0"
    />
    <ParcelEmailPicker
      v-model="group.email"
      :recipient-callsign="group.recipientCallsign"
      :disabled="locked || !!existingGroups?.some((existing) => existing.groupId === group.key)"
      @access-denied="emit('access-denied', $event)"
    />
    <div
      v-for="card in group.cards"
      :key="card.cardId"
      class="qsl-flex qsl-items-center qsl-justify-between qsl-gap-3 qsl-border-b qsl-py-3 qsl-text-sm"
    >
      <ParcelPackingCard :card="card" />
      <VButton :disabled="locked" @click="removeCard(group.key, card.cardId)">移出本次选择</VButton>
    </div>
    <VButton :disabled="locked" @click="removeGroup(group.key)">移除此组本次选择</VButton>
  </VCard>
</template>
