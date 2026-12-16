<script setup lang="ts">
import { VEmpty } from '@halo-dev/components'
import { computed } from 'vue'

const props = defineProps<{
  months: readonly { month: string; sent: number; received: number }[]
}>()

const numberFormat = new Intl.NumberFormat('zh-CN')
const number = (value: number) => numberFormat.format(value)
const step = computed(() => {
  const largest = Math.max(1, ...props.months.flatMap((month) => [month.sent, month.received]))
  const magnitude = Math.max(1, 10 ** Math.floor(Math.log10(largest / 4)))
  return Math.ceil(largest / (4 * magnitude)) * magnitude
})
const maximum = computed(() => step.value * 4)
const ticks = computed(() => [0, 1, 2, 3, 4].map((value) => value * step.value))
const left = computed(() => Math.max(64, number(maximum.value).length * 7 + 16))
const plotWidth = computed(() => Math.max(480, (props.months.length - 1) * 76))
const width = computed(() => left.value + plotWidth.value + 24)
const x = (index: number) =>
  left.value +
  (props.months.length === 1
    ? plotWidth.value / 2
    : (index * plotWidth.value) / (props.months.length - 1))
const y = (value: number) => 236 - (value / maximum.value) * 208
const sentPoints = computed(() =>
  props.months.map((month, index) => `${x(index)},${y(month.sent)}`).join(' '),
)
const receivedPoints = computed(() =>
  props.months.map((month, index) => `${x(index)},${y(month.received)}`).join(' '),
)
const allZero = computed(() =>
  props.months.every((month) => month.sent === 0 && month.received === 0),
)
</script>

<template>
  <VEmpty v-if="months.length === 0" title="暂无月度数据" message="选择月份范围后查看收发趋势。" />
  <div v-else class="qsl-space-y-4">
    <p v-if="allZero" class="qsl-text-sm qsl-text-gray-500">所选月份暂无收发记录。</p>
    <div class="qsl-flex qsl-flex-wrap qsl-gap-4 qsl-text-sm" aria-label="图例">
      <span class="qsl-flex qsl-items-center qsl-gap-2">
        <span class="flow-key flow-sent" aria-hidden="true"></span>发出（张次）
      </span>
      <span class="qsl-flex qsl-items-center qsl-gap-2">
        <span class="flow-key flow-received" aria-hidden="true"></span>收到（件）
      </span>
    </div>
    <div class="qsl-overflow-x-auto">
      <svg
        :viewBox="`0 0 ${width} 284`"
        :style="{ minWidth: `${width}px` }"
        class="qsl-block qsl-w-full"
        role="img"
        aria-label="纸质卡片月度收发趋势（UTC），详细数量见下表"
      >
        <title>发出按张次、收到按件统计，月份为 UTC</title>
        <text :x="left - 12" y="14" text-anchor="end" class="flow-label">数量</text>
        <g v-for="tick in ticks" :key="tick">
          <line :x1="left" :x2="width - 24" :y1="y(tick)" :y2="y(tick)" class="flow-grid" />
          <text :x="left - 12" :y="y(tick) + 4" text-anchor="end" class="flow-label">
            {{ number(tick) }}
          </text>
        </g>
        <polyline :points="sentPoints" class="flow-line flow-sent" />
        <polyline :points="receivedPoints" class="flow-line flow-received" />
        <g v-for="(month, index) in months" :key="month.month">
          <circle :cx="x(index)" :cy="y(month.sent)" r="4" class="flow-point flow-sent">
            <title>{{ month.month }}：发出 {{ number(month.sent) }} 张次</title>
          </circle>
          <rect
            :x="x(index) - 3"
            :y="y(month.received) - 3"
            width="6"
            height="6"
            class="flow-point flow-received"
          >
            <title>{{ month.month }}：收到 {{ number(month.received) }} 件</title>
          </rect>
          <text :x="x(index)" y="260" text-anchor="middle" class="flow-label">
            {{ month.month }}
          </text>
        </g>
      </svg>
    </div>
    <div class="qsl-table-scroll">
      <table class="qsl-data-table qsl-min-w-[320px]">
        <caption class="qsl-sr-only">
          纸质卡片月度收发数量，月份按 UTC 统计
        </caption>
        <thead>
          <tr>
            <th scope="col">月份（UTC）</th>
            <th scope="col">发出（张次）</th>
            <th scope="col">收到（件）</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="month in months" :key="month.month">
            <th scope="row" class="qsl-px-4 qsl-py-3 qsl-font-normal">{{ month.month }}</th>
            <td>{{ number(month.sent) }}</td>
            <td>{{ number(month.received) }}</td>
          </tr>
        </tbody>
      </table>
    </div>
  </div>
</template>

<style scoped>
.flow-sent {
  color: #2563eb;
}
.flow-received {
  color: #7c3aed;
  stroke-dasharray: 6 4;
}
.flow-key {
  width: 24px;
  border-top: 2px solid currentColor;
}
.flow-key.flow-received {
  border-top-style: dashed;
}
.flow-line {
  fill: none;
  stroke: currentColor;
  stroke-width: 2;
}
.flow-point {
  fill: currentColor;
}
.flow-grid {
  stroke: #e5e7eb;
  stroke-width: 1;
}
.flow-label {
  fill: #6b7280;
  font-size: 12px;
}
</style>
