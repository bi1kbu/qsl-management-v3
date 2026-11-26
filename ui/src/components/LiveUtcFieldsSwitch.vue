<script setup lang="ts">
defineProps<{ following: boolean; paused: boolean; disabled: boolean; dateOnly?: boolean }>()
const emit = defineEmits<{ change: [following: boolean] }>()
</script>

<template>
  <div class="qsl-flex qsl-flex-wrap qsl-items-center qsl-gap-x-3 qsl-gap-y-1">
    <label class="qsl-inline-flex qsl-items-center qsl-gap-2 qsl-text-sm">
      <input
        type="checkbox"
        :checked="following"
        :disabled="disabled"
        @change="emit('change', ($event.target as HTMLInputElement).checked)"
      />
      实时填入 UTC {{ dateOnly ? '日期' : '日期时间' }}
    </label>
    <span v-if="paused" class="qsl-text-xs qsl-text-gray-500">已暂停，勾选可恢复。</span>
  </div>
</template>
