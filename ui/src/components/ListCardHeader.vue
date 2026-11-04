<script setup lang="ts">
defineProps<{ title: string }>()
</script>

<template>
  <div
    class="qsl-list-header qsl-flex qsl-w-full qsl-min-w-0 qsl-flex-wrap qsl-items-center qsl-gap-3 qsl-px-4 qsl-py-3"
  >
    <div class="card-header-title !qsl-p-0 qsl-shrink-0">{{ title }}</div>
    <div class="qsl-list-toolbar qsl-min-w-0 qsl-flex-1">
      <slot />
    </div>
  </div>
</template>

<style scoped>
.qsl-list-toolbar,
.qsl-list-header :deep(.qsl-list-toolbar) {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-end;
  justify-content: flex-end;
  gap: 0.5rem;
}

.qsl-list-header :deep(.qsl-list-toolbar > .formkit-outer) {
  width: 9rem;
  max-width: 100%;
  margin: 0;
  padding-block: 0;
}

.qsl-list-header :deep(form.qsl-list-toolbar) {
  width: 100%;
  min-width: 0;
}

.qsl-list-header :deep(.qsl-list-toolbar > .formkit-outer.qsl-filter-wide) {
  width: 14rem;
}

.qsl-list-header :deep(.qsl-list-toolbar > .formkit-outer.qsl-filter-short) {
  width: 6rem;
}

.qsl-list-header :deep(.qsl-list-toolbar > .formkit-outer > .formkit-wrapper) {
  gap: 0.25rem;
}

.qsl-list-header :deep(.qsl-list-toolbar > .formkit-outer > .formkit-wrapper > .formkit-label) {
  margin: 0;
}

.qsl-list-header :deep(.qsl-list-toolbar > .formkit-outer .formkit-help) {
  margin-top: 0.25rem;
}
</style>
