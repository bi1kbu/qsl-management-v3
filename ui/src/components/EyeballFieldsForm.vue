<script setup lang="ts">
import type { EyeballFields } from '../eyeball-api'
import ClockTimePicker from './ClockTimePicker.vue'
const fields = defineModel<EyeballFields>({ required: true })
defineProps<{ disabled: boolean; readonlyCall?: boolean }>()
</script>
<template>
  <div class="qsl-grid qsl-gap-3 md:qsl-grid-cols-2">
    <FormKit
      v-model="fields.stationCallsign"
      type="text"
      label="我方完整呼号 *"
      maxlength="64"
      :disabled="disabled"
      :delay="0"
    />
    <FormKit
      v-model="fields.call"
      type="text"
      label="对方完整呼号 *"
      maxlength="64"
      :disabled="disabled"
      :readonly="readonlyCall"
      :delay="0"
    />
    <FormKit
      v-model="fields.exchangeDate"
      type="date"
      label="交换日期（UTC）*"
      :disabled="disabled"
      :delay="0"
    />
    <ClockTimePicker
      v-model="fields.exchangeTime"
      label="交换时间（UTC）*"
      :disabled="disabled"
      required
    />
    <FormKit
      v-model="fields.location"
      type="text"
      label="地点（选填）"
      maxlength="500"
      :disabled="disabled"
      :delay="0"
    />
    <FormKit
      v-model="fields.message"
      type="textarea"
      label="留言（选填）"
      maxlength="2000"
      :disabled="disabled"
      :delay="0"
    />
  </div>
</template>
