<script setup lang="ts">
import { computed } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import type { CallsignInstance, RequestFailure } from '../api'
import QsoImportPanel from '../components/QsoImportPanel.vue'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const router = useRouter()
const batchId = computed(() =>
  typeof route.params.batchId === 'string' ? route.params.batchId : '',
)

function openBatch(id: string) {
  const query = { callsignId: props.instance.callsignId }
  return router.push(
    id
      ? { name: 'QslQsoImportDetail', params: { batchId: id }, query }
      : { name: 'QslQsoImports', query },
  )
}
</script>

<template>
  <QsoImportPanel
    :instance="instance"
    :batch-id="batchId"
    @open-batch="openBatch"
    @access-denied="emit('access-denied', $event)"
  />
</template>
