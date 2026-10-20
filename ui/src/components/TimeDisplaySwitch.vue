<script setup lang="ts">
import { VButton } from '@halo-dev/components'
import { useTimeDisplay } from '../use-time-display'

const { mode, label, setMode } = useTimeDisplay()
</script>

<template>
  <div class="qsl-flex qsl-flex-wrap qsl-items-center qsl-gap-2">
    <span class="qsl-text-xs qsl-text-gray-500">时间显示</span>
    <div role="group" aria-label="时间显示时区" class="qsl-flex qsl-gap-2">
      <VButton
        size="sm"
        :type="mode === 'utc' ? 'secondary' : 'default'"
        :aria-pressed="mode === 'utc'"
        @click="setMode('utc')"
        >UTC</VButton
      >
      <VButton
        size="sm"
        :type="mode === 'local' ? 'secondary' : 'default'"
        :aria-pressed="mode === 'local'"
        @click="setMode('local')"
        >本地时区</VButton
      >
    </div>
    <span class="qsl-text-xs qsl-text-gray-500" aria-live="polite">{{ label }}</span>
  </div>
</template>
