<script setup lang="ts">
import { VAlert, VButton } from '@halo-dev/components'

defineProps<{ pending: boolean; retrying: boolean; canRetry: boolean }>()
defineEmits<{ retry: [] }>()
</script>

<template>
  <VAlert
    v-if="pending"
    :closable="false"
    type="warning"
    title="业务记录已保存，审计待补记"
    description="请先补记审计再继续修改；补记不会再次变更业务内容。"
    role="status"
  >
    <template v-if="canRetry" #actions>
      <VButton :loading="retrying" :disabled="retrying" @click="$emit('retry')">补记审计</VButton>
    </template>
  </VAlert>
</template>
