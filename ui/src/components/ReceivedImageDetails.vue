<script setup lang="ts">
import { VCard } from '@halo-dev/components'
import type { ReceivedImageView } from '../received-api'
import { receivedImageSideText } from '../received-images'
import ImagePreview from './ImagePreview.vue'
defineProps<{ images: ReceivedImageView[]; history?: boolean }>()
</script>
<template>
  <VCard :title="history ? '历史图片引用（只读）' : '当前图片'">
    <p v-if="!images.length" class="qsl-text-sm qsl-text-gray-500">
      {{ history ? '暂无历史图片引用。' : '未选入图片。' }}
    </p>
    <div v-else class="qsl-grid qsl-gap-4 md:qsl-grid-cols-2">
      <div
        v-for="(image, index) in images"
        :key="`${image.reference.attachmentName}:${index}`"
        class="qsl-min-w-0 qsl-space-y-2"
      >
        <p class="qsl-break-all qsl-text-sm">
          {{ receivedImageSideText(image.reference.side) }} · {{ image.reference.fileName }}
        </p>
        <p v-if="image.reference.purpose" class="qsl-whitespace-pre-wrap qsl-text-xs">
          用途：{{ image.reference.purpose }}
        </p>
        <ImagePreview :image="image" :alt="image.reference.fileName" />
        <p class="qsl-break-all qsl-text-xs qsl-text-gray-500">
          保存的文件路径：{{ image.reference.path }}
        </p>
      </div>
    </div>
    <p class="qsl-mt-3 qsl-text-xs qsl-text-gray-500">
      显示选入时的Halo文件名快照，并非上传原名。曾被实物引用的文件受保护；移出当前图片或软删除实物均不会删除文件。
    </p>
  </VCard>
</template>
