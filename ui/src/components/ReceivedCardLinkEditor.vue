<script setup lang="ts">
import HeaderSearchField from './HeaderSearchField.vue'
import { Toast, VAlert, VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, onScopeDispose, ref, watch } from 'vue'
import { writeFailure, type CallsignInstance, type RequestFailure } from '../api'
import type { CardType, Page } from '../card-api'
import { cardTypeText } from '../card-presentation'
import { displayReceivedCardDifference } from '../received-card-presentation'
import {
  receivedCardApi,
  commandMustKeepOriginal,
  type ReceivedCardCandidate,
  type ReceivedCardCandidateFilters,
  type ReceivedLinkInput,
  type ReceivedLinkView,
  type ReceivedMoveInput,
} from '../received-card-api'
import { useScopedRequest } from '../use-scoped-request'
import ListCardHeader from './ListCardHeader.vue'
import ListFilterBar from './ListFilterBar.vue'
import ListPagination from './ListPagination.vue'
import RequestState from './RequestState.vue'

const props = defineProps<{
  instance: CallsignInstance
  receivedId: string
  disabled: boolean
  matchedCandidates?: ReceivedCardCandidate[]
  moveSource?: ReceivedLinkView
}>()
const emit = defineEmits<{
  'access-denied': [failure: RequestFailure]
  changed: []
  busy: [value: boolean]
  dirty: [value: boolean]
  cancel: []
}>()
const candidates = useScopedRequest<Page<ReceivedCardCandidate>>()
const page = ref(1)
const type = ref<CardType | ''>('')
const keyword = ref('')
const call = ref('')
const cardId = ref('')
let appliedFilters: ReceivedCardCandidateFilters = {}
const selected = ref<{ card: ReceivedCardCandidate; reason: string }[]>([])
const saving = ref(false)
const error = ref('')
const pendingLinks = ref<ReceivedLinkInput[]>([])
const pendingMove = ref<ReceivedMoveInput>()
const pending = computed(() => !!pendingLinks.value.length || !!pendingMove.value)
const uncertain = ref(false)
const locked = computed(() => props.disabled || saving.value || !!pending.value)
const valid = computed(
  () =>
    !!selected.value.length &&
    selected.value.every(
      ({ card, reason }) => (!props.moveSource && !card.reasonRequired) || !!reason.trim(),
    ),
)
const picked = (id: string) => selected.value.some(({ card }) => card.cardId === id)
const canSelect = (card: ReceivedCardCandidate) =>
  !locked.value &&
  props.instance.permissions.p03Operate &&
  (!(props.moveSource || card.managementRequired) || props.instance.permissions.p03Manage)
watch(saving, (value) => emit('busy', value))
onScopeDispose(() => {
  emit('busy', false)
  emit('dirty', false)
})
watch(
  () => pending.value || !!selected.value.length,
  (value) => emit('dirty', value),
)
watch(candidates.failure, (failure) => {
  if (failure?.forbidden) emit('access-denied', failure)
})
async function search() {
  if (locked.value) return
  await candidates.run(() =>
    receivedCardApi.candidates(
      props.instance.callsignId,
      props.receivedId,
      page.value,
      appliedFilters,
    ),
  )
}
function searchFirstPage() {
  if (locked.value) return
  appliedFilters = {
    ...(keyword.value.trim() ? { keyword: keyword.value.trim() } : {}),
    ...(type.value ? { type: type.value } : {}),
    ...(call.value.trim() ? { call: call.value.trim() } : {}),
    ...(cardId.value.trim() ? { cardId: cardId.value.trim() } : {}),
  }
  page.value = 1
  void search()
}
function changePage(value: number) {
  page.value = value
  void search()
}
function remove(id: string) {
  selected.value = selected.value.filter(({ card }) => card.cardId !== id)
}
function choose(card: ReceivedCardCandidate) {
  if (!canSelect(card)) return
  error.value = ''
  if (picked(card.cardId)) {
    remove(card.cardId)
  } else if (props.moveSource) {
    selected.value = [{ card, reason: '' }]
  } else {
    selected.value.push({ card, reason: '' })
  }
}
async function save() {
  if (saving.value || props.disabled || !valid.value || !props.instance.permissions.p03Operate)
    return
  const { callsignId } = props.instance
  const source = props.moveSource
  if (!pending.value) {
    if (source?.cardId && source.cardVersion !== null) {
      const choice = selected.value[0]
      if (!choice || !props.instance.permissions.p03Manage) return
      pendingMove.value = {
        requestId: crypto.randomUUID(),
        sourceCardVersion: source.cardVersion,
        targetCardId: choice.card.cardId,
        targetCardVersion: choice.card.cardVersion,
        receivedVersion: choice.card.receivedVersion,
        reason: choice.reason,
      }
    } else {
      pendingLinks.value = selected.value.map(({ card, reason }) => ({
        requestId: crypto.randomUUID(),
        cardId: card.cardId,
        cardVersion: card.cardVersion,
        receivedVersion: card.receivedVersion,
        reason: reason || null,
      }))
    }
  }
  saving.value = true
  error.value = ''
  let completed = 0
  try {
    if (source?.cardId && pendingMove.value) {
      await receivedCardApi.move(callsignId, props.receivedId, source.cardId, pendingMove.value)
      pendingMove.value = undefined
      completed++
    } else {
      for (const input of [...pendingLinks.value]) {
        await receivedCardApi.link(callsignId, props.receivedId, input)
        pendingLinks.value.shift()
        remove(input.cardId)
        completed++
        uncertain.value = false
      }
    }
    uncertain.value = false
    selected.value = []
    candidates.clear()
    Toast.success(source ? '关联已移动' : '已建立所选关联')
  } catch (cause) {
    const failure = writeFailure(cause)
    error.value = completed
      ? '已建立 ' + completed + ' 条关联。其余操作未完成。' + failure.message
      : failure.message
    uncertain.value = commandMustKeepOriginal(uncertain.value, failure.status)
    if (!uncertain.value) {
      pendingLinks.value = []
      pendingMove.value = undefined
    }
    if (failure.forbidden && !uncertain.value) emit('access-denied', failure)
  } finally {
    saving.value = false
    if (completed && !error.value) emit('changed')
  }
}
</script>
<template>
  <VCard>
    <template #header>
      <ListCardHeader :title="moveSource ? '选择迁移目标卡片' : '关联已有我方卡'">
        <form class="qsl-list-toolbar" @submit.prevent="searchFirstPage">
          <HeaderSearchField
            v-model="keyword"
            class="qsl-filter-wide"
            label="搜索卡片ID或对方呼号"
            placeholder="卡片编号或对方呼号"
            maxlength="253"
            :disabled="locked"
          />
          <VButton :disabled="locked" @click="searchFirstPage">搜索</VButton>
        </form>
      </ListCardHeader>
    </template>
    <p v-if="moveSource" class="qsl-mb-3 qsl-text-sm">
      原关联：{{ moveSource.designName }} · {{ moveSource.cardId }}
    </p>
    <VAlert
      v-if="error"
      type="error"
      :closable="false"
      title="关联未完成，请核对"
      :description="error"
    />
    <div v-if="!moveSource && matchedCandidates?.length" class="qsl-mb-4">
      <p class="qsl-text-sm">匹配候选</p>
      <label
        v-for="item in matchedCandidates"
        :key="item.cardId"
        class="qsl-flex qsl-items-center qsl-justify-between qsl-gap-3 qsl-border-b qsl-py-3 qsl-text-sm"
      >
        <span>
          {{ cardTypeText(item.type) }} · {{ item.designName }} · {{ item.calls.join('、') }}
          <span class="qsl-block qsl-break-all qsl-text-xs qsl-text-gray-500">{{
            item.cardId
          }}</span>
        </span>
        <input
          type="checkbox"
          :checked="picked(item.cardId)"
          :disabled="!canSelect(item)"
          @change="choose(item)"
        />
      </label>
    </div>
    <VAlert
      v-if="pending"
      type="warning"
      :closable="false"
      title="原关联请求已保留"
      description="已保留选中的卡片和填写的原因。恢复操作后，请先核对原关联结果。"
    />
    <ListFilterBar>
      <form class="qsl-list-toolbar" @submit.prevent="searchFirstPage">
        <FormKit
          v-model="type"
          type="select"
          label="我方卡类型"
          :options="[
            { label: '全部', value: '' },
            { label: 'QSL', value: 'QSL' },
            { label: '线上眼球', value: 'EYEBALL_ONLINE' },
            { label: '线下眼球', value: 'EYEBALL_OFFLINE' },
          ]"
          :disabled="locked"
          :delay="0"
        />
        <FormKit
          v-model="call"
          type="text"
          label="对方呼号（精确）"
          :disabled="locked"
          :delay="0"
        />
        <FormKit v-model="cardId" type="text" label="准确卡片ID" :disabled="locked" :delay="0" />
        <button type="submit" :disabled="locked" hidden></button>
        <VButton :disabled="locked" @click="searchFirstPage">应用筛选</VButton>
      </form>
    </ListFilterBar>
    <RequestState
      :loading="candidates.loading.value"
      :failure="candidates.failure.value"
      @retry="search"
    />
    <template v-if="candidates.data.value">
      <VEmpty
        v-if="!candidates.data.value.items.length"
        title="没有符合条件的可关联卡片"
        message="可以调整条件，或确认需要回卡后另行创建；没有真实QSO时保持待处理。"
      />
      <div
        v-for="item in candidates.data.value.items"
        :key="item.cardId"
        class="qsl-flex qsl-items-center qsl-justify-between qsl-gap-3 qsl-border-b qsl-py-3 qsl-text-sm"
      >
        <div>
          <p>
            {{ cardTypeText(item.type) }} · {{ item.designName }} ·
            {{ item.calls.join('、') || '对方呼号未知' }}
          </p>
          <p class="qsl-break-all qsl-text-xs qsl-text-gray-500">{{ item.cardId }}</p>
        </div>
        <VButton
          :aria-pressed="picked(item.cardId)"
          :disabled="!canSelect(item)"
          @click="choose(item)"
        >
          {{ picked(item.cardId) ? '取消选择' : moveSource ? '选为目标' : '选择' }}
        </VButton>
      </div>
      <ListPagination
        :page="page"
        :size="candidates.data.value.size"
        :total="candidates.data.value.total"
        :disabled="locked"
        @change="changePage"
      />
    </template>
    <div v-for="selection in selected" :key="selection.card.cardId" class="qsl-mt-4 qsl-space-y-3">
      <p class="qsl-text-sm">
        已选：{{ selection.card.designName }} · {{ cardTypeText(selection.card.type) }} ·
        {{ selection.card.calls.join('、') || '对方呼号未知' }}
      </p>
      <VButton
        :route="{
          name: 'QslCardDetail',
          params: { cardId: selection.card.cardId },
          query: { callsignId: instance.callsignId },
        }"
        :disabled="saving || !!pending"
        >查看完整卡面</VButton
      >
      <VButton :disabled="locked" @click="remove(selection.card.cardId)">移除选择</VButton>
      <VAlert
        v-if="selection.card.differences.length"
        type="warning"
        :closable="false"
        title="来物与我方卡片存在差异或缺项"
      />
      <p
        v-for="difference in selection.card.differences.map(displayReceivedCardDifference)"
        :key="difference.field"
        class="qsl-text-sm"
      >
        {{
          difference.field === 'kind' || difference.field === 'type'
            ? '类型'
            : difference.field === 'call'
              ? '对方呼号'
              : difference.field
        }}：来物 {{ difference.receivedValue || '未知' }}；我方卡
        {{ difference.cardValue || '未知' }}
      </p>
      <FormKit
        v-model="selection.reason"
        type="textarea"
        :label="
          moveSource
            ? '迁移关联原因 *'
            : selection.card.reasonRequired
              ? '关联原因 *'
              : '关联说明（选填）'
        "
        maxlength="2000"
        :disabled="locked"
        :delay="0"
      />
    </div>
    <VButton
      v-if="selected.length"
      type="secondary"
      :loading="saving"
      :disabled="saving || disabled || !valid"
      @click="save"
    >
      {{ pending ? '重试原请求' : moveSource ? '确认迁移卡片' : '关联所选卡片' }}
    </VButton>
    <VButton v-if="moveSource" :disabled="locked" @click="emit('cancel')">取消迁移</VButton>
  </VCard>
</template>
