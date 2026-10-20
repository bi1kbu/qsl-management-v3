<script setup lang="ts">
import { VAlert, VButton, VLoading } from '@halo-dev/components'
import type { RequestFailure } from '../api'

defineProps<{ loading: boolean; failure?: RequestFailure }>()
defineEmits<{ retry: [] }>()
</script>

<template>
  <div
    v-if="loading"
    class="qsl-flex qsl-flex-col qsl-items-center qsl-gap-3 qsl-py-8 qsl-text-sm qsl-text-gray-500"
    role="status"
    aria-live="polite"
  >
    <VLoading />
    <p>正在加载…</p>
  </div>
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
