<script setup lang="ts">
import { VAlert, VButton } from '@halo-dev/components'

defineProps<{ pending: boolean; warnings: string[]; retrying: boolean; canRetry: boolean }>()
defineEmits<{ retry: [] }>()
</script>

<template>
  <VAlert
    v-if="pending || warnings.length"
    :closable="false"
    type="warning"
    :title="pending ? '通联已保存，共享资料补充未完成' : '共享资料补充提示'"
    role="status"
  >
    <template #description>
      <p v-if="pending">请继续完成共享资料补充后再编辑此通联。</p>
      <ul v-if="warnings.length" class="qsl-list-disc qsl-pl-4">
        <li v-for="warning in warnings" :key="warning">{{ warning }}</li>
      </ul>
    </template>
    <template v-if="pending && canRetry" #actions>
      <VButton :loading="retrying" :disabled="retrying" @click="$emit('retry')"
        >继续补充共享资料</VButton
      >
    </template>
  </VAlert>
</template>
