<script setup lang="ts">
import { RouterLink } from 'vue-router'
import type { CardSummary } from '../card-api'
import { cardStageText } from '../card-presentation'
import { displayInstant, displayTimeText } from '../time-display'
import { useTimeDisplay } from '../use-time-display'

defineProps<{
  items: CardSummary[]
  page?: number
  pending?: boolean
  deleted?: boolean
  detailRoute?: string
}>()
const { timeZone } = useTimeDisplay()
</script>

<template>
  <div class="qsl-overflow-x-auto">
    <table class="qsl-w-full qsl-min-w-[680px] qsl-border-collapse qsl-text-left qsl-text-xs">
      <thead class="qsl-border-b qsl-border-gray-100 qsl-bg-gray-50 qsl-text-gray-500">
        <tr>
          <th class="qsl-px-4 qsl-py-3 qsl-font-medium">卡款 / 编号</th>
          <th class="qsl-px-4 qsl-py-3 qsl-font-medium">状态</th>
          <th class="qsl-px-4 qsl-py-3 qsl-font-medium">通联数</th>
          <th class="qsl-px-4 qsl-py-3 qsl-font-medium">创建</th>
          <th class="qsl-px-4 qsl-py-3 qsl-font-medium">操作</th>
        </tr>
      </thead>
      <tbody class="qsl-divide-y qsl-divide-gray-100 qsl-text-gray-700">
        <tr v-for="card in items" :key="card.cardId" class="hover:qsl-bg-gray-50">
          <td class="qsl-px-4 qsl-py-3">
            <strong class="qsl-font-medium">{{ card.designName }}</strong>
            <p class="qsl-mt-1 qsl-break-all qsl-text-gray-500">{{ card.cardId }}</p>
          </td>
          <td class="qsl-px-4 qsl-py-3">
            <p>{{ cardStageText(card) }}</p>
            <p v-if="card.deleted">已软删除</p>
            <p v-if="card.auditPending" class="qsl-text-amber-700">审计待补记</p>
          </td>
          <td class="qsl-px-4 qsl-py-3">{{ card.qsoCount }}</td>
          <td class="qsl-px-4 qsl-py-3 qsl-tabular-nums">
            {{ displayTimeText(displayInstant(card.createdAt, timeZone)) }}
            <p class="qsl-mt-1 qsl-text-gray-500">{{ card.createdBy }}</p>
          </td>
          <td class="qsl-px-4 qsl-py-3">
            <RouterLink
              class="qsl-whitespace-nowrap qsl-underline qsl-underline-offset-2"
              :to="{
                name: detailRoute || 'QslCardDetail',
                params: { cardId: card.cardId },
                query: {
                  callsignId: card.callsignId,
                  page: page || 1,
                  ...(deleted ? { deleted: 'true' } : pending ? { pending: 'true' } : {}),
                },
              }"
              >查看</RouterLink
            >
          </td>
        </tr>
      </tbody>
    </table>
  </div>
</template>
