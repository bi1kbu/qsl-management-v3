<script setup lang="ts">
import { watch } from 'vue'
import type { RequestFailure } from '../api'
import { auditApi, type AuditEntrySummary, type AuditEvent } from '../audit-api'
import { auditValueText } from '../audit-presentation'
import { useScopedRequest } from '../use-scoped-request'
import RequestState from './RequestState.vue'

const props = defineProps<{ item: AuditEntrySummary; callsignId?: string }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const detail = useScopedRequest<AuditEvent>()
const load = () => detail.run(() => auditApi.detail(props.item, props.callsignId))

function toggle(event: Event) {
  if ((event.target as HTMLDetailsElement).open) void load()
  else detail.clear()
}
watch(detail.failure, (failure) => {
  if (failure?.forbidden) emit('access-denied', failure)
})
</script>

<template>
  <details @toggle="toggle">
    <summary class="qsl-cursor-pointer qsl-underline qsl-underline-offset-2">
      展开详情 · {{ item.changeCount }} 项字段
    </summary>
    <RequestState :loading="detail.loading.value" :failure="detail.failure.value" @retry="load" />
    <template v-if="detail.data.value">
      <p class="qsl-my-3 qsl-break-all qsl-text-gray-500">事件 ID：{{ detail.data.value.id }}</p>
      <p v-if="!detail.data.value.changes.length">此事件未记录字段前后值。</p>
      <table v-else class="qsl-w-full qsl-border-collapse qsl-text-left">
        <thead>
          <tr>
            <th scope="col" class="qsl-p-2">字段</th>
            <th scope="col" class="qsl-p-2">变更前</th>
            <th scope="col" class="qsl-p-2">变更后</th>
          </tr>
        </thead>
        <tbody>
          <tr
            v-for="(change, index) in detail.data.value.changes"
            :key="index"
            class="qsl-border-t qsl-border-gray-100"
          >
            <td class="qsl-break-all qsl-p-2 qsl-align-top">{{ change.field }}</td>
            <td class="qsl-whitespace-pre-wrap qsl-break-all qsl-p-2 qsl-align-top">
              {{ auditValueText(change.before) }}
            </td>
            <td class="qsl-whitespace-pre-wrap qsl-break-all qsl-p-2 qsl-align-top">
              {{ auditValueText(change.after) }}
            </td>
          </tr>
        </tbody>
      </table>
    </template>
  </details>
</template>
