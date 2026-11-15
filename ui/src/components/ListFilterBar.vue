<template>
  <div class="qsl-list-filter-bar">
    <div v-if="$slots.default" class="qsl-list-toolbar qsl-flex-auto">
      <slot />
    </div>
    <div v-if="$slots.actions" class="qsl-list-toolbar qsl-ml-auto qsl-justify-end">
      <slot name="actions" />
    </div>
  </div>
</template>
