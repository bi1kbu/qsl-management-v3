<script setup lang="ts">
import { RouterLink, useRoute } from 'vue-router'
import {
  isElectronicCard,
  electronicCardStatus,
  electronicAttemptStatus,
  type CardRecord,
} from '../card-records-api'
import { cardListQuery } from '../card-navigation'
import {
  cardContactTime,
  cardDeliveryText,
  cardQsoDateRange,
  cardStageText,
  cardTypeText,
} from '../card-presentation'
import { useTimeDisplay } from '../use-time-display'
import { useListExpansion } from '../use-list-expansion'
import ExpandButton from './ExpandButton.vue'
import TableSortHeader from './TableSortHeader.vue'
import type { OrderDirection } from '../table-order'

const props = defineProps<{
  items: CardRecord[]
  page?: number
  pending?: boolean
  deleted?: boolean
  detailRoute?: string
  sortable?: boolean
  idOrder?: OrderDirection
}>()
const emit = defineEmits<{ sort: [order: OrderDirection] }>()
const slots = defineSlots<{ expanded?: (props: { card: CardRecord }) => unknown }>()
const { timeZone } = useTimeDisplay()
const route = useRoute()
const { expandedId: expandedCardId, toggle } = useListExpansion(() => props.items)

function clickRow(event: MouseEvent, cardId: string) {
  if (!slots.expanded || (event.target instanceof Element && event.target.closest('a,button')))
    return
  if (window.getSelection()?.isCollapsed === false) return
  toggle(cardId)
}
</script>

<template>
  <div class="qsl-table-scroll" :class="{ 'qsl-expandable-cards': slots.expanded }">
    <table class="qsl-data-table qsl-min-w-[680px]">
      <thead>
        <tr>
          <th>对方呼号</th>
          <th>通联 / 交换</th>
          <th>办理状态</th>
          <TableSortHeader
            v-if="sortable"
            label="卡片编号 / 卡款"
            :direction="idOrder"
            @sort="emit('sort', $event)"
          />
          <th v-else>卡片编号 / 卡款</th>
        </tr>
      </thead>
      <tbody>
        <template v-for="card in items" :key="card.cardId">
          <tr
            :class="{
              'qsl-cursor-pointer': slots.expanded,
              'qsl-bg-gray-50': expandedCardId === card.cardId,
            }"
            @click="clickRow($event, card.cardId)"
          >
            <td>
              <div class="qsl-flex qsl-items-center qsl-gap-1">
                <ExpandButton
                  v-if="slots.expanded"
                  :open="expandedCardId === card.cardId"
                  :controls="`more-${card.cardId}`"
                  :label="`${card.cardId} 的办理信息`"
                  @toggle="toggle(card.cardId)"
                />
                <strong
                  :id="`call-${card.cardId}`"
                  class="qsl-break-words qsl-font-medium qsl-text-gray-900"
                  >{{ card.identity.calls.join('、') || '对方呼号未记录' }}</strong
                >
              </div>
              <p class="qsl-mt-1 qsl-text-xs qsl-text-gray-600">
                我方 {{ card.identity.stationCallsigns.join('、') || '呼号未记录' }}
              </p>
              <RouterLink
                class="qsl-inline-flex qsl-min-h-7 qsl-items-center qsl-whitespace-nowrap qsl-rounded qsl-px-1 qsl-underline qsl-underline-offset-2 focus-visible:qsl-outline focus-visible:qsl-outline-2"
                :aria-describedby="`call-${card.cardId} ${card.cardId}`"
                :to="{
                  name: isElectronicCard(card)
                    ? 'QslEqslCardDetail'
                    : detailRoute || 'QslCardDetail',
                  params: { cardId: card.cardId },
                  query: {
                    callsignId: card.callsignId,
                    ...cardListQuery(route.query),
                    page: page || 1,
                    ...(deleted ? { deleted: 'true' } : pending ? { pending: 'true' } : {}),
                  },
                }"
                >查看详情</RouterLink
              >
            </td>
            <td>
              <p>
                {{
                  !isElectronicCard(card) && card.type?.startsWith('EYEBALL_')
                    ? cardTypeText(card.type)
                    : isElectronicCard(card)
                      ? '电子 QSL 卡 · 1 条 QSO'
                      : `纸质 QSL 卡 · ${card.qsoCount} 条 QSO`
                }}
              </p>
              <template v-if="card.identity.qso">
                <p class="qsl-tabular-nums">
                  {{
                    cardContactTime(card.identity.qso.qsoDate, card.identity.qso.timeOn, timeZone)
                  }}
                </p>
                <p>
                  {{ card.identity.qso.band || '波段未记录' }} ·
                  {{ card.identity.qso.mode || '模式未记录' }}
                </p>
              </template>
              <p v-else-if="card.identity.qsoDateRange" class="qsl-tabular-nums">
                {{
                  cardQsoDateRange(
                    card.identity.qsoDateRange,
                    isElectronicCard(card) ? 1 : card.qsoCount,
                  )
                }}
              </p>
              <p v-else-if="card.identity.exchange" class="qsl-tabular-nums">
                {{
                  cardContactTime(
                    card.identity.exchange.exchangeDate,
                    card.identity.exchange.exchangeTime,
                    timeZone,
                  )
                }}
              </p>
              <template v-if="isElectronicCard(card) || !card.type?.startsWith('EYEBALL_')">
                <p v-if="!card.identity.activities.length" class="qsl-text-xs qsl-text-gray-600">
                  活动未记录
                </p>
                <p v-else class="qsl-break-words">
                  活动 ·
                  {{
                    card.identity.activities[0].activityName ||
                    card.identity.activities[0].activityId
                  }}
                  <span v-if="card.identity.activities.length > 1"
                    >等 {{ card.identity.activities.length }} 个活动</span
                  >
                </p>
              </template>
              <p v-else-if="card.identity.occasion" class="qsl-break-words">
                场合 · {{ card.identity.occasion }}
              </p>
            </td>
            <td>
              <template v-if="isElectronicCard(card)">
                <p>{{ electronicCardStatus(card) }}</p>
                <p>{{ electronicAttemptStatus(card) }}</p>
              </template>
              <template v-else
                ><p>{{ cardStageText(card) }}</p>
                <p>{{ cardDeliveryText(card.delivery) }}</p>
                <p v-if="card.deleted">已软删除</p></template
              >
              <p v-if="card.auditPending" class="qsl-text-amber-700">审计待补记</p>
            </td>
            <td>
              <p :id="card.cardId" class="qsl-break-all">
                <span class="qsl-sr-only">卡片编号 </span>{{ card.cardId }}
              </p>
              <p class="qsl-mt-1 qsl-text-xs qsl-text-gray-600">
                {{
                  isElectronicCard(card)
                    ? `模板 ${card.electronic.templateName}`
                    : `卡款 ${card.designName}`
                }}
              </p>
            </td>
          </tr>
          <tr
            v-if="slots.expanded && expandedCardId === card.cardId"
            :id="`more-${card.cardId}`"
            class="qsl-bg-gray-50"
          >
            <td colspan="4" class="qsl-p-0">
              <div class="qsl-max-w-[100cqi] qsl-px-4 qsl-py-3">
                <slot name="expanded" :card="card" />
              </div>
            </td>
          </tr>
        </template>
      </tbody>
    </table>
  </div>
</template>

<style scoped>
.qsl-expandable-cards {
  container-type: inline-size;
}
</style>
