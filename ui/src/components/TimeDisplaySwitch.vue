<script setup lang="ts">
import { useTimeDisplay } from '../use-time-display'

const { mode, setMode } = useTimeDisplay()
const localTimeZone = Intl.DateTimeFormat().resolvedOptions().timeZone

function selectMode(event: Event) {
  const value = (event.target as HTMLSelectElement).value
  if (value === 'utc' || value === 'local') setMode(value)
}
</script>

<template>
  <label class="qsl-flex qsl-min-w-0 qsl-items-center qsl-gap-2">
    <span class="qsl-shrink-0 qsl-text-xs qsl-text-gray-500">时区</span>
    <select
      :value="mode"
      :class="{ 'max-sm:qsl-w-20': mode === 'utc' }"
      class="qsl-h-9 qsl-min-w-0 qsl-max-w-full qsl-rounded qsl-border qsl-border-gray-300 qsl-bg-white qsl-px-3 qsl-text-sm qsl-text-gray-700 focus:qsl-border-gray-500 focus:qsl-outline-none"
      @change="selectMode"
    >
      <option value="utc">UTC</option>
      <option value="local">本地 · {{ localTimeZone }}</option>
    </select>
  </label>
</template>
