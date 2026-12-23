<script setup lang="ts">
import { computed, ref, watch } from 'vue'

const props = defineProps<{
  image: { url: string | null; unavailableReason: string | null } | null
  alt: string
  previewOnly?: boolean
  emptyText?: string
}>()
const failed = ref(false)
watch(
  () => props.image?.url,
  () => {
    failed.value = false
  },
)
const error = computed(
  () =>
    props.image?.unavailableReason ||
    (failed.value
      ? '图片加载失败，请核对原图片是否仍可访问。'
      : props.image && !props.image.url
        ? '图片链接尚未就绪。'
        : ''),
)
const linkAttrs = computed(() =>
  props.previewOnly
    ? undefined
    : {
        href: props.image?.url,
        target: '_blank',
        rel: 'noopener noreferrer',
        'aria-label': `打开${props.alt}大图`,
      },
)
</script>

<template>
  <component :is="previewOnly ? 'span' : 'figure'" class="qsl-block qsl-min-w-0">
    <span v-if="!image" class="qsl-block qsl-text-xs qsl-text-gray-500">{{
      emptyText || '未设置展示图'
    }}</span>
    <span
      v-else-if="error"
      role="status"
      class="qsl-block qsl-rounded qsl-border qsl-border-amber-200 qsl-bg-amber-50 qsl-p-3 qsl-text-xs qsl-text-amber-800"
    >
      {{ error }}
    </span>
    <component
      v-else-if="image.url"
      :is="previewOnly ? 'span' : 'a'"
      v-bind="linkAttrs"
      class="qsl-block qsl-max-w-full"
      :class="previewOnly ? 'qsl-w-full' : 'qsl-w-fit'"
    >
      <img
        :src="image.url"
        :alt="alt"
        loading="lazy"
        class="qsl-max-h-80 qsl-max-w-full qsl-rounded qsl-border qsl-border-gray-100 qsl-object-contain"
        @error="failed = true"
      />
      <span v-if="!previewOnly" class="qsl-mt-1 qsl-block qsl-text-xs qsl-text-gray-500"
        >查看大图 ↗</span
      >
    </component>
  </component>
</template>
