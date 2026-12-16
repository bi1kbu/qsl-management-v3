<script setup lang="ts">
import { VAlert, VButton, VCard } from '@halo-dev/components'
import { ref, watch } from 'vue'
import type { CallsignInstance } from '../api'
import { readCardFlowReport, type CardFlowReport } from '../card-flow-api'
import { useScopedRequest } from '../use-scoped-request'
import CardFlowChart from './CardFlowChart.vue'
import RequestState from './RequestState.vue'

const props = defineProps<{ instance: CallsignInstance }>()
const from = ref('')
const to = ref('')
const report = useScopedRequest<CardFlowReport>()

async function load() {
  if (!props.instance.permissions.canManageExistingCards) {
    report.clear()
    return
  }
  const result = await report.run(() =>
    readCardFlowReport(props.instance.callsignId, from.value || undefined, to.value || undefined),
  )
  if (result) {
    from.value = result.from
    to.value = result.to
  }
}

watch(
  [() => props.instance.callsignId, () => props.instance.permissions.canManageExistingCards],
  () => {
    from.value = ''
    to.value = ''
    void load()
  },
  { immediate: true, flush: 'sync' },
)
</script>

<template>
  <VCard v-if="instance.permissions.canManageExistingCards" title="月度收发趋势">
    <div class="qsl-space-y-4">
      <p class="qsl-text-sm qsl-text-gray-500">
        按 UTC 月份统计纸质 QSL
        和眼球卡，保留已删除、作废记录的历史收发。每次邮寄或面交按卡片张次计数，重寄计入当月；收到的卡片逐件计数。电子卡和其他纪念物不计入。
      </p>
      <div class="qsl-flex qsl-flex-wrap qsl-items-end qsl-gap-3">
        <FormKit
          v-model="from"
          type="month"
          label="开始月份（UTC）"
          :delay="0"
          :disabled="report.loading.value"
        />
        <FormKit
          v-model="to"
          type="month"
          label="结束月份（UTC）"
          :delay="0"
          :disabled="report.loading.value"
        />
        <VButton :disabled="report.loading.value || !from || !to || from > to" @click="load">
          查询
        </VButton>
      </div>
      <p class="qsl-text-xs qsl-text-gray-500">默认最近 12 个月，可查询连续 1 至 120 个月。</p>
      <RequestState :loading="report.loading.value" :failure="report.failure.value" @retry="load" />
      <template v-if="report.data.value">
        <VAlert
          v-if="report.data.value.unknownSentDate || report.data.value.unknownReceivedDate"
          :closable="false"
          type="info"
          title="部分历史记录缺少实际日期"
          :description="`本实例全部历史中，有 ${report.data.value.unknownSentDate} 张次发出记录、${report.data.value.unknownReceivedDate} 件收卡记录无法确定月份，未计入下方趋势。未使用建卡或登记日期替代。`"
        />
        <CardFlowChart :months="report.data.value.months" />
      </template>
    </div>
  </VCard>
</template>
