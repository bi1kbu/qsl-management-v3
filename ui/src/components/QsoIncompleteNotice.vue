<script setup lang="ts">
import { VAlert } from '@halo-dev/components'
import { computed } from 'vue'
import type { QsoInput } from '../api'
import { qsoMissingFields } from '../qso-form'

const props = defineProps<{ input: QsoInput }>()
const missing = computed(() => qsoMissingFields(props.input))
</script>

<template>
  <VAlert v-if="missing.length" :closable="false" type="info" title="通联资料有缺项">
    <template #description>
      <p>以下最低资料尚未齐全。编辑时可以保留未知，保存前需再次确认；已填资料仍须合法。</p>
      <ul class="qsl-list-disc qsl-pl-4">
        <li v-for="item in missing" :key="item">{{ item }}</li>
      </ul>
    </template>
  </VAlert>
</template>
