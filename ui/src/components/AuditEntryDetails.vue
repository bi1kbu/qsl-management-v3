<script setup lang="ts">
import TableSortHeader from './TableSortHeader.vue'
import { useTableSort } from '../table-order'
import { onMounted, watch } from 'vue'
import type { RequestFailure } from '../api'
import { auditApi, type AuditEntrySummary, type AuditEvent } from '../audit-api'
import { auditFieldText, auditValueText } from '../audit-presentation'
import { useScopedRequest } from '../use-scoped-request'
import RequestState from './RequestState.vue'

const props = defineProps<{ item: AuditEntrySummary; callsignId?: string }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const detail = useScopedRequest<AuditEvent>()
const changes = useTableSort(() => detail.data.value?.changes ?? [], {
  field: (change) => auditFieldText(detail.data.value?.resource ?? '', change.field),
})
const load = () => detail.run(() => auditApi.detail(props.item, props.callsignId))

onMounted(load)
watch(detail.failure, (failure) => {
  if (failure?.forbidden) emit('access-denied', failure)
})
</script>

<template>
  <div>
    <RequestState :loading="detail.loading.value" :failure="detail.failure.value" @retry="load" />
    <template v-if="detail.data.value">
      <p class="qsl-my-3 qsl-break-all qsl-text-gray-500">事件编号：{{ detail.data.value.id }}</p>
      <p v-if="!detail.data.value.changes.length">这次操作没有记录具体变更。</p>
      <table v-else class="qsl-data-table qsl-data-table-compact">
        <thead>
          <tr>
            <TableSortHeader
              label="变更项目"
              :direction="changes.direction('field')"
              @sort="changes.sort('field', $event)"
            />
            <th scope="col">变更前</th>
            <th scope="col">变更后</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="(change, index) in changes.rows.value" :key="index">
            <td class="qsl-break-all">
              {{ auditFieldText(detail.data.value.resource, change.field) }}
            </td>
            <td class="qsl-whitespace-pre-wrap qsl-break-all">
              {{ auditValueText(change.before) }}
            </td>
            <td class="qsl-whitespace-pre-wrap qsl-break-all">
              {{ auditValueText(change.after) }}
            </td>
          </tr>
        </tbody>
      </table>
    </template>
  </div>
</template>
