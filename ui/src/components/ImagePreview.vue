<script setup lang="ts">
import { computed, ref, watch } from 'vue'

const props = defineProps<{
  image: { url: string | null; unavailableReason: string | null } | null
  alt: string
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
</script>

<template>
  <figure class="qsl-min-w-0">
    <p v-if="!image" class="qsl-text-xs qsl-text-gray-500">未设置展示图</p>
    <p
      v-else-if="error"
      role="status"
      class="qsl-rounded qsl-border qsl-border-amber-200 qsl-bg-amber-50 qsl-p-3 qsl-text-xs qsl-text-amber-800"
    >
      {{ error }}
    </p>
    <a
      v-else-if="image.url"
      :href="image.url"
      target="_blank"
      rel="noopener noreferrer"
      class="qsl-block qsl-w-fit qsl-max-w-full"
      :aria-label="`打开${alt}大图`"
    >
      <img
        :src="image.url"
        :alt="alt"
        loading="lazy"
        class="qsl-max-h-80 qsl-max-w-full qsl-rounded qsl-border qsl-border-gray-100 qsl-object-contain"
        @error="failed = true"
      />
      <span class="qsl-mt-1 qsl-block qsl-text-xs qsl-text-gray-500">查看大图 ↗</span>
    </a>
  </figure>
</template>
