<script setup lang="ts">
import type { Attachment } from '@halo-dev/api-client'
import { VButton } from '@halo-dev/components'
import { utils } from '@halo-dev/ui-shared'
import { ref } from 'vue'
import { photoSides, type CardDesignPhotos } from '../card-design-photos'
import ImagePreview from './ImagePreview.vue'
import MyImageSelector from './MyImageSelector.vue'

defineProps<{ readonly?: boolean; disabled?: boolean }>()
const photos = defineModel<CardDesignPhotos>({ required: true })
const choosing = ref<(typeof photoSides)[number]>()

function select(attachment: Attachment) {
  if (!choosing.value) return
  photos.value = {
    ...photos.value,
    [choosing.value.key]: {
      attachmentName: attachment.metadata.name,
      url: utils.attachment.getUrl(attachment) || null,
      unavailableReason: null,
    },
  }
}
</script>

<template>
  <div class="qsl-space-y-3">
    <div class="qsl-grid qsl-gap-4 sm:qsl-grid-cols-2">
      <div v-for="side in photoSides" :key="side.key" class="qsl-min-w-0 qsl-space-y-2">
        <p class="qsl-text-sm qsl-font-medium">
          {{ side.label }}
          <span v-if="photos.displaySide === side.value"> · 显示面</span>
          <span v-if="photos.printSide === side.value"> · 打印面</span>
        </p>
        <ImagePreview
          :image="photos[side.key]"
          :alt="`卡款${side.label}`"
          empty-text="未设置图片"
        />
        <div v-if="!readonly" class="qsl-flex qsl-flex-wrap qsl-gap-2">
          <VButton :disabled="disabled" @click="choosing = side">
            {{ photos[side.key] ? '更换' : '上传或选择' }}{{ side.label }}图片
          </VButton>
          <VButton
            v-if="photos[side.key]"
            :disabled="disabled"
            @click="photos = { ...photos, [side.key]: null }"
          >
            移除{{ side.label }}图片
          </VButton>
        </div>
      </div>
    </div>
    <template v-if="!readonly">
      <div class="qsl-grid qsl-gap-4 sm:qsl-grid-cols-2">
        <FormKit
          type="select"
          label="显示面"
          help="前台选卡时展示。"
          :options="photoSides"
          :model-value="photos.displaySide"
          :delay="0"
          @update:model-value="photos = { ...photos, displaySide: $event }"
        />
        <FormKit
          type="select"
          label="打印面"
          help="作为关联模板的预览底图，底图不打印。"
          :options="photoSides"
          :model-value="photos.printSide"
          :delay="0"
          @update:model-value="photos = { ...photos, printSide: $event }"
        />
      </div>
      <p class="qsl-text-xs qsl-text-gray-500">
        两面图片均可留空，显示面和打印面可选同一面。所选面无图时保持空白。移除图片不会删除 Halo
        附件。
      </p>
      <MyImageSelector
        v-if="choosing"
        :selection-help="`选择或上传卡款${choosing.label}图片。显示面可在前台选卡时展示。`"
        @select="select"
        @close="choosing = undefined"
      />
    </template>
  </div>
</template>
