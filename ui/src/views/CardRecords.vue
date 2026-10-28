<script setup lang="ts">
import { VAlert, VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import type { CallsignInstance, RequestFailure } from '../api'
import { cardApi, type CardFilters, type CardListItem, type Page } from '../card-api'
import { cardFiltersFromQuery, cardFiltersQuery } from '../card-navigation'
import CardFilterChoices from '../components/CardFilterChoices.vue'
import CardTable from '../components/CardTable.vue'
import ListPagination from '../components/ListPagination.vue'
import RequestState from '../components/RequestState.vue'
import { useScopedRequest } from '../use-scoped-request'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const router = useRouter()
const page = computed(() => {
  const value = Number(route.query.page || 1)
  return Number.isSafeInteger(value) && value > 0 ? value : 1
})
const deleted = computed(() => route.query.deleted === 'true')
const pending = computed(() => !deleted.value && route.query.pending === 'true')
const filters = computed(() => cardFiltersFromQuery(route.query))
const filtered = computed(() => Object.keys(filters.value).length > 0)
const draft = ref({
  type: '',
  exchangeId: '',
  cardDesignId: '',
  batchId: '',
  stage: '',
  released: '',
  delivery: '',
})
const choosing = ref(false)
watch(
  [filters, () => props.instance.callsignId],
  ([value]) => {
    draft.value = {
      type: value.type || '',
      exchangeId: value.exchangeId || '',
      cardDesignId: value.cardDesignId || '',
      batchId: value.batchId || '',
      stage: value.stage || '',
      released: value.released === undefined ? '' : String(value.released),
      delivery: value.delivery || '',
    }
    choosing.value = false
  },
  { immediate: true },
)
const { data, loading, failure, run, clear } = useScopedRequest<Page<CardListItem>>()
const deniedDeleted = computed(() => deleted.value && !props.instance.permissions.viewDeletedCards)
const load = () => {
  if (deniedDeleted.value) {
    clear()
    return Promise.resolve(undefined)
  }
  return run(() =>
    deleted.value
      ? cardApi.deletedCards(props.instance.callsignId, page.value, filters.value)
      : pending.value
        ? cardApi.pendingCards(props.instance.callsignId, page.value, filters.value)
        : cardApi.cards(props.instance.callsignId, page.value, filters.value),
  )
}
watch([page, pending, deleted, deniedDeleted, filters, () => props.instance.callsignId], load, {
  immediate: true,
})
watch(failure, (value) => {
  if (value?.forbidden) emit('access-denied', value)
})
const turnPage = (value: number) =>
  router.push({
    query: {
      callsignId: props.instance.callsignId,
      page: value,
      ...(deleted.value ? { deleted: 'true' } : pending.value ? { pending: 'true' } : {}),
      ...cardFiltersQuery(filters.value),
    },
  })
function submitFilters() {
  const value: CardFilters = {
    ...(draft.value.type ? { type: draft.value.type as CardFilters['type'] } : {}),
    ...(draft.value.exchangeId.trim() ? { exchangeId: draft.value.exchangeId.trim() } : {}),
    ...(draft.value.cardDesignId.trim() ? { cardDesignId: draft.value.cardDesignId.trim() } : {}),
    ...(draft.value.batchId.trim() ? { batchId: draft.value.batchId.trim() } : {}),
    ...(draft.value.stage ? { stage: draft.value.stage as CardFilters['stage'] } : {}),
    ...(draft.value.released ? { released: draft.value.released === 'true' } : {}),
    ...(draft.value.delivery ? { delivery: draft.value.delivery as CardFilters['delivery'] } : {}),
  }
  void router.push({
    query: {
      callsignId: props.instance.callsignId,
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
</script>

<template>
  <VCard
    :title="`${instance.callsign} · ${deleted ? '已软删除卡片' : pending ? '待补审计卡片' : '卡片记录'}`"
    :body-class="['!qsl-p-0']"
  >
    <template #actions
      ><div class="qsl-flex qsl-flex-wrap qsl-gap-2">
        <VButton
          size="sm"
          :route="{
            name: 'QslCardRecords',
            query: modeQuery(pending ? 'all' : 'pending'),
          }"
          >{{ pending ? '全部记录' : '待补审计' }}</VButton
        >
        <VButton
          v-if="instance.permissions.viewDeletedCards"
          size="sm"
          :route="{
            name: 'QslCardRecords',
            query: modeQuery(deleted ? 'all' : 'deleted'),
          }"
          >{{ deleted ? '正常记录' : '已软删除' }}</VButton
        >
        <VButton
          v-if="instance.permissions.p03Operate"
          type="secondary"
          size="sm"
          :route="{ name: 'QslCardCreate', query: { callsignId: instance.callsignId } }"
          >创建 QSL 卡片</VButton
        >
      </div></template
    >
    <div class="qsl-border-b qsl-border-gray-100 qsl-p-4">
      <form class="qsl-space-y-3" @submit.prevent="submitFilters">
        <div class="qsl-grid qsl-gap-3 md:qsl-grid-cols-2 xl:qsl-grid-cols-3">
          <FormKit
            v-model="draft.type"
            type="select"
            label="卡片类型"
            :options="[
              { label: '全部类型', value: '' },
              { label: 'QSL 卡', value: 'QSL' },
              { label: '线上眼球卡', value: 'EYEBALL_ONLINE' },
              { label: '线下眼球卡', value: 'EYEBALL_OFFLINE' },
            ]"
            :delay="0"
          />
          <FormKit v-model="draft.exchangeId" type="text" label="来源眼球登记 ID" :delay="0" />
          <FormKit
            v-model="draft.cardDesignId"
            type="text"
            label="卡款编号"
            help="可从下方分页列表选择；已删除卡款的历史卡片可输入编号查询。"
            :delay="0"
          />
          <FormKit
            v-model="draft.batchId"
            type="text"
            label="批次编号"
            help="可从下方分页列表选择。"
            :delay="0"
          />
          <FormKit
            v-model="draft.stage"
            type="select"
            label="制作阶段"
            :options="[
              { label: '全部阶段', value: '' },
              { label: '待制卡', value: 'CREATION' },
              { label: '待重新制卡', value: 'REWORK' },
              { label: '已制卡', value: 'MADE' },
            ]"
            :delay="0"
          />
          <FormKit
            v-model="draft.released"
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
              { label: '退包处理中', value: 'RETURN_PENDING' },
              { label: '待面交', value: 'OFFLINE_PENDING' },
              { label: '面交状态未知', value: 'OFFLINE_UNKNOWN' },
              { label: '已面交', value: 'HANDED_OVER' },
            ]"
            :delay="0"
          />
        </div>
        <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
          <VButton type="secondary" size="sm" @click="submitFilters">查询卡片</VButton>
          <VButton
            size="sm"
            @click="
              router.push({
                query: modeQuery(deleted ? 'deleted' : pending ? 'pending' : 'all', false),
              })
            "
            >清空筛选</VButton
          >
          <VButton size="sm" @click="choosing = !choosing">{{
            choosing ? '收起卡款与批次选择' : '选择卡款与批次'
          }}</VButton>
        </div>
      </form>
      <CardFilterChoices
        v-if="choosing"
        :instance="instance"
        :card-design-id="draft.cardDesignId.trim()"
        :batch-id="draft.batchId.trim()"
        class="qsl-mt-4"
        @design="
          (id) => {
            draft.cardDesignId = id
            draft.batchId = ''
          }
        "
        @batch="(id) => (draft.batchId = id)"
        @access-denied="(value) => emit('access-denied', value)"
      />
    </div>
    <VAlert v-if="deniedDeleted" type="warning" :closable="false" title="无权查看已软删除卡片" />
    <RequestState :loading="loading" :failure="failure" @retry="load" />
    <template v-if="data">
      <VEmpty
        v-if="data.items.length === 0"
        :title="
          filtered
            ? '没有符合筛选的卡片'
            : deleted
              ? '此页没有已软删除卡片'
              : pending
                ? '没有待补审计的卡片'
                : page === 1
                  ? '尚无卡片记录'
                  : '此页没有记录'
        "
        :message="
          filtered
            ? '请调整筛选条件后重试。'
            : deleted
              ? '软删除不会释放库存或来源关联；可在详情逐级退回后释放。'
              : pending
                ? '业务写入与审计均已确认。'
                : '从 QSL 制卡或眼球换卡创建卡片。'
        "
      />
      <CardTable v-else :items="data.items" :page="page" :pending="pending" :deleted="deleted" />
    </template>
    <template v-if="data" #footer
      ><ListPagination :page="page" :size="data.size" :total="data.total" @change="turnPage"
    /></template>
  </VCard>
</template>
