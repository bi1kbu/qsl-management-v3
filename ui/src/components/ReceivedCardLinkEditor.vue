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
} from '../received-card-api'
import { createSubmission } from '../submission'
import { useScopedRequest } from '../use-scoped-request'
import ListCardHeader from './ListCardHeader.vue'
import ListFilterBar from './ListFilterBar.vue'
import ListPagination from './ListPagination.vue'
import RequestState from './RequestState.vue'

const props = defineProps<{ instance: CallsignInstance; receivedId: string; disabled: boolean }>()
const emit = defineEmits<{
  'access-denied': [failure: RequestFailure]
  changed: []
  busy: [value: boolean]
  dirty: [value: boolean]
}>()
const candidates = useScopedRequest<Page<ReceivedCardCandidate>>()
const page = ref(1)
const type = ref<CardType | ''>('')
const keyword = ref('')
const call = ref('')
const cardId = ref('')
let appliedFilters: ReceivedCardCandidateFilters = {}
const selected = ref<ReceivedCardCandidate>()
const displayedDifferences = computed(
  () => selected.value?.differences.map(displayReceivedCardDifference) ?? [],
)
const reason = ref('')
const saving = ref(false)
const error = ref('')
const submission = createSubmission()
const pending = ref<ReceivedLinkInput>()
const uncertain = ref(false)
const locked = computed(() => props.disabled || saving.value || !!pending.value)
const canLink = computed(
  () =>
    props.instance.permissions.p03Operate &&
    (!selected.value?.managementRequired || props.instance.permissions.p03Manage),
)
watch(saving, (value) => emit('busy', value))
onScopeDispose(() => {
  emit('busy', false)
  emit('dirty', false)
})
watch(
  () => !!pending.value || !!selected.value || !!reason.value,
  (value) => emit('dirty', value),
)
watch(candidates.failure, (failure) => {
  if (failure?.forbidden) emit('access-denied', failure)
})
async function search() {
  if (locked.value) return
  selected.value = undefined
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
function choose(value: ReceivedCardCandidate) {
  if (locked.value) return
  selected.value = value
  reason.value = ''
  error.value = ''
}
async function save() {
  const candidate = selected.value
  if (saving.value || props.disabled || !candidate || !canLink.value) return
  if (!pending.value && candidate.reasonRequired && !reason.value.trim()) {
    error.value = '请填写差异关联原因后继续。'
    return
  }
  if (!pending.value) {
    const body = {
      cardId: candidate.cardId,
      cardVersion: candidate.cardVersion,
      receivedVersion: candidate.receivedVersion,
      reason: reason.value || null,
    }
    pending.value = { ...body, requestId: submission.forBody(body) }
  }
  saving.value = true
  error.value = ''
  try {
    await receivedCardApi.link(props.instance.callsignId, props.receivedId, pending.value)
    pending.value = undefined
    uncertain.value = false
    selected.value = undefined
    reason.value = ''
    candidates.clear()
    Toast.success('已建立当前关联；不会新增卡片或占用库存。')
    emit('changed')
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
    saving.value = false
  }
}
</script>
<template>
  <VCard>
    <template #header>
      <ListCardHeader title="关联已有我方卡">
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
    <p class="qsl-mb-3 qsl-text-xs qsl-text-gray-500">
      仅查找本实例未软删除、未释放的我方卡。关联不修改卡面、库存或QSO确认；改关联先解除，再选择另一张卡。
    </p>
    <VAlert
      v-if="error"
      type="error"
      :closable="false"
      title="关联未完成，请核对"
      :description="error"
    />
    <VAlert
      v-if="pending"
      type="warning"
      :closable="false"
      title="原关联请求已保留"
      description="当前选择、版本与原因已冻结。恢复后请重试原请求，核对实际结果。"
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
          label="对方完整呼号（精确）"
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
        <VButton :disabled="locked" @click="choose(item)">核对关联</VButton>
      </div>
      <ListPagination
        :page="page"
        :size="candidates.data.value.size"
        :total="candidates.data.value.total"
        :disabled="locked"
        @change="changePage"
      />
    </template>
    <div v-if="selected" class="qsl-mt-4 qsl-space-y-3">
      <p class="qsl-text-sm">
        已选：{{ selected.designName }} · {{ cardTypeText(selected.type) }} ·
        {{ selected.calls.join('、') || '对方呼号未知' }}
      </p>
      <VButton
        :route="{
          name: 'QslCardDetail',
          params: { cardId: selected.cardId },
          query: { callsignId: instance.callsignId },
        }"
        :disabled="saving || !!pending"
        >查看完整卡面快照</VButton
      >
      <VAlert
        v-if="selected.differences.length"
        type="warning"
        :closable="false"
        title="来物与我方卡片存在差异或缺项"
      />
      <p v-for="(difference, index) in displayedDifferences" :key="index" class="qsl-text-sm">
        {{
          difference.field === 'kind' || difference.field === 'type'
            ? '类型'
            : difference.field === 'call'
              ? '对方完整呼号'
              : difference.field
        }}：来物 {{ difference.receivedValue || '未知' }}；我方卡
        {{ difference.cardValue || '未知' }}
      </p>
      <p v-if="!selected.differences.length" class="qsl-text-sm qsl-text-gray-600">
        已核对类型和对方完整呼号，没有需说明的差异。
      </p>
      <FormKit
        v-model="reason"
        type="textarea"
        :label="selected.reasonRequired ? '差异关联原因 *' : '关联说明（选填）'"
        maxlength="2000"
        :disabled="locked"
        :delay="0"
      />
      <VAlert
        v-if="!canLink"
        type="info"
        :closable="false"
        title="当前无此关联操作权限"
        description="错误更正后的再次关联需要P03管理权限。"
      />
      <VButton
        type="secondary"
        :loading="saving"
        :disabled="
          saving || disabled || !canLink || (!pending && selected.reasonRequired && !reason.trim())
        "
        @click="save"
        >{{ pending ? '重试原关联请求' : '确认关联此卡' }}</VButton
      >
    </div>
  </VCard>
</template>
