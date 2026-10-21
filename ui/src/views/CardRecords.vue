<script setup lang="ts">
import { VAlert, VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import type { CallsignInstance, RequestFailure } from '../api'
import { cardApi, type CardSummary, type Page } from '../card-api'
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
const { data, loading, failure, run, clear } = useScopedRequest<Page<CardSummary>>()
const deniedDeleted = computed(() => deleted.value && !props.instance.permissions.viewDeletedCards)
const load = () => {
  if (deniedDeleted.value) {
    clear()
    return Promise.resolve(undefined)
  }
  return run(() =>
    deleted.value
      ? cardApi.deletedCards(props.instance.callsignId, page.value)
      : pending.value
        ? cardApi.pendingCards(props.instance.callsignId, page.value)
        : cardApi.cards(props.instance.callsignId, page.value),
  )
}
watch([page, pending, deleted, deniedDeleted], load, { immediate: true })
watch(failure, (value) => {
  if (value?.forbidden) emit('access-denied', value)
})
const turnPage = (value: number) =>
  router.push({
    query: {
      callsignId: props.instance.callsignId,
      page: value,
      ...(deleted.value ? { deleted: 'true' } : pending.value ? { pending: 'true' } : {}),
    },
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
            query: { callsignId: instance.callsignId, ...(pending ? {} : { pending: 'true' }) },
          }"
          >{{ pending ? '全部记录' : '待补审计' }}</VButton
        >
        <VButton
          v-if="instance.permissions.viewDeletedCards"
          size="sm"
          :route="{
            name: 'QslCardRecords',
            query: { callsignId: instance.callsignId, ...(deleted ? {} : { deleted: 'true' }) },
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
    <VAlert v-if="deniedDeleted" type="warning" :closable="false" title="无权查看已软删除卡片" />
    <RequestState :loading="loading" :failure="failure" @retry="load" />
    <template v-if="data">
      <VEmpty
        v-if="data.items.length === 0"
        :title="
          deleted
            ? '此页没有已软删除卡片'
            : pending
              ? '没有待补审计的卡片'
              : page === 1
                ? '尚无卡片记录'
                : '此页没有记录'
        "
        :message="
          deleted
            ? '软删除不会释放库存或 QSO 关联；可在详情逐级退回后释放。'
            : pending
              ? '业务写入与审计均已确认。'
              : '从 QSL 制卡选择真实通联、卡款和批次，核对后创建。'
        "
      />
      <CardTable v-else :items="data.items" :page="page" :pending="pending" :deleted="deleted" />
    </template>
    <template v-if="data" #footer
      ><ListPagination :page="page" :size="data.size" :total="data.total" @change="turnPage"
    /></template>
  </VCard>
</template>
