<script setup lang="ts">
defineProps<{ label: string; placeholder?: string; maxlength?: string; disabled?: boolean }>()
const model = defineModel<string>({ required: true })

// A fast Enter can submit before FormKit commits its model. Publish the native edit immediately.
function updateKeyword(event: Event) {
  if (event.target instanceof HTMLInputElement) model.value = event.target.value
}
</script>

<template>
  <div class="qsl-header-search qsl-min-w-0 qsl-max-w-full" @input="updateKeyword">
    <FormKit
      type="search"
      :model-value="model"
      :aria-label="label"
      :placeholder="placeholder ?? label"
      :maxlength="maxlength"
      :disabled="disabled"
      outer-class="!qsl-m-0 !qsl-py-0"
      :delay="0"
    />
  </div>
</template>
