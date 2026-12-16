<script setup lang="ts">
import { orderDirection, type OrderDirection } from '../table-order'
import HeaderSearchField from '../components/HeaderSearchField.vue'
import ListCardHeader from '../components/ListCardHeader.vue'
import ListFilterBar from '../components/ListFilterBar.vue'
import ListFilterToggle from '../components/ListFilterToggle.vue'
import { VAlert, VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import type { CallsignInstance, RequestFailure } from '../api'
import { type CardFilters, type Page } from '../card-api'
import { cardRecordsApi, isElectronicCard, type CardRecord } from '../card-records-api'
import { displayInstant, displayTimeText } from '../time-display'
import { useTimeDisplay } from '../use-time-display'
import { cardFiltersFromQuery, cardFiltersQuery } from '../card-navigation'
import CardFilterChoices from '../components/CardFilterChoices.vue'
import CardTable from '../components/CardTable.vue'
import CardRowPreview from '../components/CardRowPreview.vue'
import ListPagination from '../components/ListPagination.vue'
import RequestState from '../components/RequestState.vue'
import RecordExportButton from '../components/RecordExportButton.vue'
import { useScopedRequest } from '../use-scoped-request'

const props = defineProps<{
  instance: CallsignInstance
  deliveryForm: 'PAPER' | 'ELECTRONIC'
  eyeballOnly?: boolean
}>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const { timeZone } = useTimeDisplay()
const electronic = computed(() => props.deliveryForm === 'ELECTRONIC')
const listRoute = computed(() =>
  electronic.value
    ? 'QslEqslRecords'
    : props.eyeballOnly
      ? 'QslEyeballProduction'
      : 'QslCardRecords',
)
const router = useRouter()
const page = computed(() => {
  const value = Number(route.query.page || 1)
  return Number.isSafeInteger(value) && value > 0 ? value : 1
})
const idOrder = computed(() => orderDirection(route.query.idOrder))
function sortCards(direction: OrderDirection) {
  void router.push({ query: { ...route.query, idOrder: direction, page: '1' } })
}
const deleted = computed(() => !electronic.value && route.query.deleted === 'true')
const pending = computed(() => !deleted.value && route.query.pending === 'true')
const filters = computed<CardFilters>(() => {
  const value = cardFiltersFromQuery(route.query)
  if (props.eyeballOnly) {
    return { ...value, type: value.type === 'QSL' ? undefined : value.type, eyeballOnly: true }
  }
  if (!electronic.value) return value
  return {
    ...(value.keyword ? { keyword: value.keyword } : {}),
    ...(value.delivery === 'VOIDED' ? { delivery: value.delivery } : {}),
  }
})
const filtered = computed(() =>
  Object.entries(filters.value).some(
    ([key, value]) => key !== 'eyeballOnly' && value !== undefined,
  ),
)
const draft = ref({
  keyword: '',
  type: '',
  exchangeId: '',
  cardDesignId: '',
  stage: '',
  released: '',
  delivery: '',
})
const choosing = ref(false)
watch(
  [filters, () => props.instance.callsignId],
  ([value]) => {
    draft.value = {
      keyword: value.keyword || '',
      type: value.type || '',
      exchangeId: value.exchangeId || '',
      cardDesignId: value.cardDesignId || '',
      stage: value.stage || '',
      released: value.released === undefined ? '' : String(value.released),
      delivery: value.delivery || '',
    }
    choosing.value = false
  },
  { immediate: true },
)
const { data, loading, failure, run, clear } = useScopedRequest<Page<CardRecord>>()
const deniedDeleted = computed(() => deleted.value && !props.instance.permissions.viewDeletedCards)
const load = () => {
  if (deniedDeleted.value) {
    clear()
    return Promise.resolve(undefined)
  }
  return run(() =>
    cardRecordsApi.list(
      props.instance.callsignId,
      page.value,
      { ...filters.value, idOrder: idOrder.value },
      {
        deliveryForm: props.deliveryForm,
        deleted: deleted.value,
        pending: pending.value,
      },
    ),
  )
}
watch(
  [page, pending, deleted, deniedDeleted, filters, idOrder, () => props.instance.callsignId],
  load,
  {
    immediate: true,
  },
)
watch(failure, (value) => {
  if (value?.forbidden) emit('access-denied', value)
})
const turnPage = (value: number) =>
  router.push({
    query: {
      callsignId: props.instance.callsignId,
      page: value,
      idOrder: idOrder.value,
      ...(deleted.value ? { deleted: 'true' } : pending.value ? { pending: 'true' } : {}),
      ...cardFiltersQuery(filters.value),
    },
  })
function submitFilters() {
  const value: CardFilters = {
    ...(draft.value.keyword.trim() ? { keyword: draft.value.keyword.trim() } : {}),
    ...(draft.value.type ? { type: draft.value.type as CardFilters['type'] } : {}),
    ...(draft.value.exchangeId.trim() ? { exchangeId: draft.value.exchangeId.trim() } : {}),
    ...(draft.value.cardDesignId.trim() ? { cardDesignId: draft.value.cardDesignId.trim() } : {}),
    ...(draft.value.stage ? { stage: draft.value.stage as CardFilters['stage'] } : {}),
    ...(draft.value.released ? { released: draft.value.released === 'true' } : {}),
    ...(draft.value.delivery ? { delivery: draft.value.delivery as CardFilters['delivery'] } : {}),
  }
  void router.push({
    query: {
      callsignId: props.instance.callsignId,
      idOrder: idOrder.value,
      ...(deleted.value ? { deleted: 'true' } : pending.value ? { pending: 'true' } : {}),
      ...cardFiltersQuery(value),
    },
  })
}
const modeQuery = (mode: 'all' | 'pending' | 'deleted', retain = true) => ({
  callsignId: props.instance.callsignId,
  ...(retain ? cardFiltersQuery(filters.value) : {}),
  ...(mode === 'pending' ? { pending: 'true' } : mode === 'deleted' ? { deleted: 'true' } : {}),
})
const clearFilters = () =>
  router.push({
    query: modeQuery(deleted.value ? 'deleted' : pending.value ? 'pending' : 'all', false),
  })
</script>

<template>
  <VCard :body-class="['!qsl-p-0']">
    <template #header>
      <ListCardHeader
        :title="`${instance.callsign} · ${deleted ? '已删除卡片' : pending ? '待补审计卡片' : electronic ? '电子卡记录' : eyeballOnly ? '眼球卡制卡签发' : '卡片记录'}`"
      >
        <form class="qsl-list-toolbar" @submit.prevent="submitFilters">
          <ListFilterToggle
            v-if="!electronic && instance.permissions.viewDeletedCards"
            :active="deleted"
            :route="{
              name: listRoute,
              query: modeQuery(deleted ? 'all' : 'deleted'),
            }"
            >已删除</ListFilterToggle
          >
          <HeaderSearchField
            v-model="draft.keyword"
            class="qsl-filter-wide"
            maxlength="253"
            label="搜索编号或双方呼号"
            placeholder="输入部分编号或呼号"
          />
          <VButton @click="submitFilters">查询卡片</VButton>
          <RecordExportButton
            :callsign-id="instance.callsignId"
            kind="cards"
            :query="{ ...filters, idOrder, deliveryForm, deleted, pending }"
            :total="data?.total"
            :disabled="loading || !!failure || deniedDeleted"
            @access-denied="(value) => emit('access-denied', value)"
          />
          <VButton
            v-if="!electronic && instance.permissions.p03Operate"
            type="secondary"
            :route="{
              name: eyeballOnly ? 'QslEyeballCreate' : 'QslCardCreate',
              query: { callsignId: instance.callsignId },
            }"
            >{{ eyeballOnly ? '创建眼球卡' : '创建纸质 QSL 卡' }}</VButton
          >
          <VButton
            v-if="
              electronic &&
              (instance.permissions.p03Operate || instance.permissions.p03Manage) &&
              !instance.blocked
            "
            type="secondary"
            :route="{ name: 'QslEqslBuild', query: { callsignId: instance.callsignId } }"
            >制作电子卡</VButton
          >
        </form>
      </ListCardHeader>
    </template>
    <ListFilterBar>
      <form class="qsl-list-toolbar" @submit.prevent="submitFilters">
        <FormKit
          v-if="electronic"
          v-model="draft.delivery"
          type="select"
          label="交付状态"
          :options="[
            { label: '全部状态', value: '' },
            { label: '已作废', value: 'VOIDED' },
          ]"
          :delay="0"
        />
        <template v-else>
          <FormKit
            v-model="draft.type"
            type="select"
            label="卡片类型"
            :options="[
              { label: '全部类型', value: '' },
              ...(eyeballOnly ? [] : [{ label: 'QSL 卡', value: 'QSL' }]),
              { label: '线上眼球卡', value: 'EYEBALL_ONLINE' },
              { label: '线下眼球卡', value: 'EYEBALL_OFFLINE' },
            ]"
            :delay="0"
          />
          <FormKit v-model="draft.exchangeId" type="text" label="来源眼球登记 ID" :delay="0" />
          <FormKit v-model="draft.cardDesignId" type="text" label="卡款编号" :delay="0" />
          <FormKit
            v-model="draft.stage"
            outer-class="qsl-filter-short"
            type="select"
            label="制作阶段"
            :options="[
              { label: '全部阶段', value: '' },
              { label: '待制卡', value: 'CREATION' },
              { label: '已制卡', value: 'MADE' },
            ]"
            :delay="0"
          />
          <FormKit
            v-model="draft.released"
            outer-class="qsl-filter-short"
            type="select"
            label="是否释放"
            :options="[
              { label: '全部', value: '' },
              { label: '未释放', value: 'false' },
              { label: '已释放', value: 'true' },
            ]"
            :delay="0"
          />
          <FormKit
            v-model="draft.delivery"
            type="select"
            label="交付状态"
            :options="[
              { label: '全部状态', value: '' },
              { label: '未打包', value: 'UNPACKED' },
              { label: '待投递', value: 'AWAITING_DISPATCH' },
              { label: '已投递未确认', value: 'DISPATCHED' },
              { label: '已确认收到', value: 'RECEIVED' },
              { label: '包裹操作待补审计', value: 'OPERATION_PENDING' },
              { label: '已取回待重寄', value: 'WAITING_RESEND' },
              { label: '已作废', value: 'VOIDED' },
              { label: '面交状态未知', value: 'OFFLINE_UNKNOWN' },
              { label: '已面交', value: 'HANDED_OVER' },
            ]"
            :delay="0"
          />
        </template>
        <button type="submit" class="btn btn-md btn-default">应用筛选</button>
        <VButton @click="clearFilters">清空筛选</VButton>
        <VButton v-if="!electronic" @click="choosing = !choosing">{{
          choosing ? '收起卡款选择' : '选择卡款'
        }}</VButton>
        <VButton
          :route="{
            name: listRoute,
            query: modeQuery(pending ? 'all' : 'pending'),
          }"
          >{{ pending ? '全部记录' : '待补审计' }}</VButton
        >
      </form>
    </ListFilterBar>
    <p v-if="!electronic" class="qsl-px-4 qsl-py-2 qsl-text-xs qsl-text-gray-500">
      从“选择卡款”入口选择；已删除卡款的历史卡片可输入编号查询。
    </p>
    <div v-if="choosing" class="qsl-border-b qsl-border-gray-100 qsl-p-4">
      <CardFilterChoices
        :instance="instance"
        :card-design-id="draft.cardDesignId.trim()"
        @design="
          (id) => {
            draft.cardDesignId = id
          }
        "
      />
    </div>
    <VAlert v-if="deniedDeleted" type="warning" :closable="false" title="无权查看已删除卡片" />
    <RequestState :loading="loading" :failure="failure" @retry="load" />
    <template v-if="data">
      <VEmpty
        v-if="!data.items.length && data.total > 0"
        title="当前页没有卡片"
        :message="`当前条件下共有 ${data.total} 张卡片。`"
      >
        <template #actions><VButton @click="turnPage(1)">返回第一页</VButton></template>
      </VEmpty>
      <VEmpty
        v-else-if="!data.items.length"
        :title="
          filtered
            ? '没有符合筛选的卡片'
            : deleted
              ? '没有已删除的卡片'
              : pending
                ? '没有待补审计的卡片'
                : electronic
                  ? '尚无电子卡记录'
                  : '尚无卡片记录'
        "
        :message="
          filtered
            ? '可以调整关键词或筛选条件。'
            : deleted
              ? '删除会隐藏卡片，库存耗用和来源关联仍然保留。'
              : pending
                ? '需要继续补记审计的卡片会列在这里。'
                : electronic
                  ? '此呼号制成电子卡后，可在这里查看卡片和发送状态。'
                  : instance.permissions.p03Operate
                    ? '有通联记录时可点「创建 QSL 卡片」。眼球卡从「眼球换卡」登记中创建。'
                    : '此呼号有卡片后，可在这里查看制作和交付状态。'
        "
      >
        <template v-if="filtered" #actions>
          <VButton @click="clearFilters">清除查询条件</VButton>
        </template>
      </VEmpty>
      <CardTable
        :detail-route="eyeballOnly ? 'QslEyeballCardDetail' : undefined"
        v-else
        :items="data.items"
        :page="page"
        :pending="pending"
        :deleted="deleted"
        sortable
        :id-order="idOrder"
        @sort="sortCards"
      >
        <template #expanded="{ card }">
          <div v-if="isElectronicCard(card)" class="qsl-space-y-1 qsl-text-sm">
            <p>创建人：{{ card.createdBy }}</p>
            <p>制卡时间：{{ displayTimeText(displayInstant(card.createdAt, timeZone)) }}</p>
            <p>卡图模板：{{ card.electronic.templateName }}</p>
          </div>
          <CardRowPreview v-else :card="card" @access-denied="emit('access-denied', $event)" />
        </template>
      </CardTable>
    </template>
    <template v-if="data" #footer
      ><ListPagination :page="page" :size="data.size" :total="data.total" @change="turnPage"
    /></template>
  </VCard>
</template>
