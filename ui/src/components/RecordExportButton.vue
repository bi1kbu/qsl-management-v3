<script setup lang="ts">
import { VButton } from '@halo-dev/components'
import { onScopeDispose, ref, watch } from 'vue'
import {
  exportRecords,
  recordExportFailure,
  type RecordExportKind,
  type RecordExportQuery,
} from '../record-export-api'
import type { RequestFailure } from '../request-failure'
import { saveFile } from '../save-download'

const props = defineProps<{
  callsignId: string
  kind: RecordExportKind
  query: RecordExportQuery
  total?: number
  disabled?: boolean
}>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const busy = ref(false)
const error = ref('')
const completed = ref(false)
let revision = 0
function reset() {
  revision++
  busy.value = false
  error.value = ''
  completed.value = false
}
watch(() => JSON.stringify([props.callsignId, props.kind, props.query, props.disabled]), reset, {
  flush: 'sync',
})
onScopeDispose(reset)

async function download() {
  if (busy.value || props.disabled || !props.total) return
  error.value = ''
  completed.value = false
  if (props.total > 5000) {
    error.value = '最多导出 5000 条，请收窄筛选范围；不会截取部分记录。'
    return
  }
  const current = ++revision
  busy.value = true
  try {
    const result = await exportRecords(props.callsignId, props.kind, { ...props.query })
    if (current !== revision) return
    saveFile(result.blob, result.filename)
    completed.value = true
  } catch (cause) {
    const failure = await recordExportFailure(cause)
    if (current !== revision) return
    error.value = failure.message
    if (failure.forbidden) emit('access-denied', failure)
  } finally {
    if (current === revision) busy.value = false
  }
}
</script>

<template>
  <div class="qsl-min-w-0 qsl-max-w-full qsl-space-y-1">
    <VButton
      :disabled="disabled || !total || busy"
      :loading="busy"
      title="按当前已应用筛选导出全部匹配记录，最多 5000 条"
      @click="download"
      >导出 CSV</VButton
    >
    <p v-if="error" class="qsl-break-words qsl-text-xs qsl-text-red-600" role="alert">
      {{ error }}
    </p>
    <p v-else-if="completed" class="qsl-text-xs qsl-text-gray-500" role="status">
      已发起 CSV 下载，请核对浏览器下载列表。
    </p>
  </div>
</template>
