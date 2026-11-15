<script setup lang="ts">
import { VAlert, VButton } from '@halo-dev/components'
import type { RequestFailure } from '../api'
import LoadingHint from './LoadingHint.vue'

defineProps<{ loading: boolean; failure?: RequestFailure }>()
defineEmits<{ retry: [] }>()
</script>

<template>
  <LoadingHint v-if="loading" :loading="loading" />
  <VAlert
    :closable="false"
    v-else-if="failure"
    type="error"
    :title="failure.forbidden ? '无权访问' : '读取失败'"
    :description="failure.message"
    role="alert"
  >
    <template #actions>
      <VButton @click="$emit('retry')">重新读取</VButton>
    </template>
  </VAlert>
</template>
