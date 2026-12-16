<script setup lang="ts">
import type { TelemetryPreview, TelemetryReportDetail } from '../telemetry-api'

defineProps<{ data: TelemetryPreview | TelemetryReportDetail }>()
</script>

<template>
  <details class="qsl-mt-3 qsl-min-w-0 qsl-space-y-2 qsl-text-sm">
    <summary class="qsl-cursor-pointer">查看报文原文</summary>
    <p v-if="!('outcome' in data)">
      这份报文仅供预览，未发送。报告编号和参与设置版本为示例，正式上报时以实际发送的内容为准。
    </p>
    <p v-else-if="data.outcome === 'SUCCEEDED'">接收方已确认收到这份报告。</p>
    <p v-else-if="data.attemptCount === 0 && !data.lastAttemptAt">这份报告尚未发送。</p>
    <p v-else>接收方尚未确认收到这份报告。</p>
    <p>这里只显示报文正文，不含请求头或密钥。</p>
    <pre
      class="qsl-max-w-full qsl-select-text qsl-whitespace-pre-wrap qsl-break-all qsl-rounded-md qsl-bg-gray-50 qsl-p-3 qsl-font-mono qsl-text-sm"
      >{{ data.requestBody }}</pre
    >
  </details>
</template>
