<script setup lang="ts">
import { useId } from 'vue'
import ExpandButton from './ExpandButton.vue'

defineProps<{ open: boolean; label: string }>()
defineEmits<{ toggle: [] }>()
const panelId = `qsl-disclosure-${useId()}`
</script>

<template>
  <div class="qsl-disclosure">
    <ExpandButton :open="open" :label="label" :controls="panelId" @toggle="$emit('toggle')">
      {{ label }}
    </ExpandButton>
    <div v-if="open" :id="panelId" class="qsl-mt-2 qsl-text-sm">
      <slot />
    </div>
  </div>
</template>
