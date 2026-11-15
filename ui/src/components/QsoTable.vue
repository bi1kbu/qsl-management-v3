<script setup lang="ts">
import type { Qso } from '../api'
import { RouterLink } from 'vue-router'
import type { LocationQuery } from 'vue-router'
import { displayQsoTime, displayTimeText } from '../time-display'
import { useTimeDisplay } from '../use-time-display'
import { useListExpansion } from '../use-list-expansion'
import ListDisclosure from './ListDisclosure.vue'

const props = defineProps<{
  items: Qso[]
  page?: number
  detailRoute?: string
  routeQuery?: LocationQuery
  deleted?: boolean
  selectedIds?: string[]
}>()
const emit = defineEmits<{ select: [id: string, selected: boolean] }>()
const { timeZone, label } = useTimeDisplay()
const { expandedId, toggle } = useListExpansion(() => props.items)
</script>

<template>
  <div class="qsl-table-scroll">
    <table class="qsl-data-table qsl-min-w-[760px]">
      <thead>
        <tr>
          <th v-if="selectedIds" scope="col">选择</th>
          <th scope="col">开始时间（{{ label }}）</th>
          <th scope="col">我方呼号</th>
          <th scope="col">对方呼号</th>
          <th scope="col">模式</th>
          <th scope="col">波段 / 频率</th>
          <th scope="col">位置资料</th>
          <th scope="col">操作</th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="qso in items" :key="qso.qsoId">
          <td v-if="selectedIds">
            <FormKit
              type="checkbox"
              :model-value="selectedIds.includes(qso.qsoId)"
              :aria-label="`选择 ${qso.call || qso.qsoId}`"
              @update:model-value="emit('select', qso.qsoId, Boolean($event))"
            />
          </td>
          <td class="qsl-whitespace-nowrap qsl-tabular-nums">
            {{ displayTimeText(displayQsoTime(qso.qsoDate, qso.timeOn, timeZone)) }}
          </td>
          <td class="qsl-break-words">
            {{ qso.stationCallsign || '未知' }}
          </td>
          <td class="qsl-break-words">
            <strong class="qsl-font-medium qsl-text-gray-900">{{ qso.call || '未知' }}</strong>
            <p v-if="qso.auditPending" class="qsl-mt-1 qsl-text-gray-500">审计待补记</p>
            <p v-if="qso.referencePending" class="qsl-mt-1 qsl-text-gray-500">共享资料补充未完成</p>
          </td>
          <td>{{ qso.mode || '未知' }}</td>
          <td>
            <div>{{ qso.band || '波段未知' }}</div>
            <span class="qsl-break-words qsl-text-gray-500">
              {{ qso.freq ? `${qso.freq} MHz` : '频率未知' }}
            </span>
          </td>
          <td class="qsl-min-w-[18rem] qsl-max-w-sm">
            <ListDisclosure
              :open="expandedId === qso.qsoId"
              label="查看双方位置"
              @toggle="toggle(qso.qsoId)"
            >
              <dl
                class="qsl-mt-3 qsl-grid qsl-grid-cols-[8rem_minmax(0,1fr)] qsl-gap-x-3 qsl-gap-y-2"
              >
                <dt class="qsl-text-gray-500">我方通联地点（城市）</dt>
                <dd class="qsl-whitespace-pre-line qsl-break-words">{{ qso.myCity || '未知' }}</dd>
                <dt class="qsl-text-gray-500">我方网格</dt>
                <dd class="qsl-break-words">{{ qso.myGridsquare || '未知' }}</dd>
                <dt class="qsl-text-gray-500">对方通联地点</dt>
                <dd class="qsl-whitespace-pre-line qsl-break-words">{{ qso.qth || '未知' }}</dd>
                <dt class="qsl-text-gray-500">对方邮寄地址</dt>
                <dd class="qsl-whitespace-pre-line qsl-break-words">{{ qso.address || '未知' }}</dd>
                <dt class="qsl-text-gray-500">对方网格</dt>
                <dd class="qsl-break-words">{{ qso.gridsquare || '未知' }}</dd>
              </dl>
            </ListDisclosure>
          </td>
          <td>
            <p v-if="deleted" class="qsl-mb-1 qsl-text-gray-500">已软删除 · 库存与卡片关联保留</p>
            <RouterLink
              class="qsl-whitespace-nowrap qsl-underline qsl-underline-offset-2"
              :to="{
                name: detailRoute || 'QslQsoDetail',
                params: { qsoId: qso.qsoId },
                query: { ...routeQuery, callsignId: qso.callsignId, page: String(page || 1) },
              }"
              >查看</RouterLink
            >
          </td>
        </tr>
      </tbody>
    </table>
  </div>
</template>
