<script setup lang="ts">
import { VButton, VLoading } from '@halo-dev/components'
import type { RequestFailure } from '../api'

defineProps<{ loading: boolean; failure?: RequestFailure }>()
defineEmits<{ retry: [] }>()
</script>

<template>
  <div v-if="loading" class="qsl-state" role="status" aria-live="polite">
    <VLoading />
    <p>正在加载…</p>
  </div>
  <div v-else-if="failure" class="qsl-state qsl-error" role="alert">
    <h2>{{ failure.forbidden ? '无权访问' : '读取失败' }}</h2>
    <p>{{ failure.message }}</p>
    <VButton @click="$emit('retry')">重新读取</VButton>
  </div>
</template>
