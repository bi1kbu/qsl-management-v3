<script setup lang="ts">
import type { QsoTag } from '../api'

defineProps<{
  activityTags?: readonly string[]
  dynamicTags?: readonly QsoTag[]
}>()
</script>

<template>
  <ul class="qsl-flex qsl-flex-wrap qsl-gap-1">
    <li
      v-for="label in activityTags"
      :key="label"
      class="qsl-max-w-full qsl-break-words qsl-rounded qsl-bg-gray-100 qsl-px-2 qsl-py-0.5"
    >
      {{ label }}
    </li>
    <li
      v-for="tag in dynamicTags"
      :key="`${tag.source}:${tag.label}`"
      class="qsl-max-w-full qsl-break-words qsl-rounded qsl-bg-gray-100 qsl-px-2 qsl-py-0.5"
    >
      {{ tag.label }}<span class="qsl-ml-1 qsl-text-xs qsl-text-gray-600">{{ tag.source }}</span>
    </li>
  </ul>
</template>
