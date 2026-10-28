<script setup lang="ts">
import type { Attachment } from '@halo-dev/api-client'
import { Toast, VButton, VCard } from '@halo-dev/components'
import { utils } from '@halo-dev/ui-shared'
import { ref } from 'vue'
import type { ReceivedImageView } from '../received-api'
import type { ReceivedImageDraft } from '../received-images'
import ImagePreview from './ImagePreview.vue'
import MyImageSelector from './MyImageSelector.vue'
const images = defineModel<ReceivedImageDraft[]>({ required: true })
const props = defineProps<{ disabled: boolean; references: ReceivedImageView[] }>()
const selecting = ref(false)
const replacing = ref<number>()
function open(index?: number) {
  if (props.disabled) return
  replacing.value = index
  selecting.value = true
}
function selected(attachment: Attachment) {
  if (props.disabled) return
  const index = replacing.value
  const name = attachment.metadata.name
  if (images.value.some((image, i) => image.input.attachmentName === name && i !== index)) {
    Toast.warning('此图片已在当前列表中，可直接调整其正反面或用途。')
    return
  }
  const previous = index === undefined ? undefined : images.value[index]
  const input = {
    attachmentName: name,
    side: previous?.input.side ?? ('OTHER' as const),
    purpose: previous?.input.purpose ?? null,
  }
  const reference = props.references.find((image) => image.reference.attachmentName === name)
  const view: ReceivedImageView = reference ?? {
    reference: {
      ...input,
      path: '',
      fileName: attachment.spec.displayName || attachment.metadata.name,
    },
    url: utils.attachment.getUrl(attachment) || null,
    unavailableReason: null,
  }
  const draft = { input, view }
  if (index === undefined) images.value = [...images.value, draft]
  else images.value = images.value.map((value, i) => (i === index ? draft : value))
}
function remove(index: number) {
  if (!props.disabled) images.value = images.value.filter((_, i) => i !== index)
}
</script>
<template>
  <VCard title="当前图片（选填）">
    <p class="qsl-mb-3 qsl-text-xs qsl-text-gray-500">
      每次选入一张本人图片，可重复添加多张并标明正面、反面或用途。移除和替换仅在保存后生效，原引用保留在历史中，不删除文件。
    </p>
    <div class="qsl-grid qsl-gap-4 md:qsl-grid-cols-2">
      <div
        v-for="(image, index) in images"
        :key="image.input.attachmentName"
        class="qsl-min-w-0 qsl-space-y-2 qsl-rounded qsl-border qsl-border-gray-200 qsl-p-3"
      >
        <p class="qsl-break-all qsl-text-sm">{{ image.view.reference.fileName }}</p>
        <ImagePreview :image="image.view" :alt="image.view.reference.fileName" />
        <FormKit
          v-model="image.input.side"
          type="select"
          :label="`图片 ${index + 1} 正反面`"
          :options="[
            { label: '正面', value: 'FRONT' },
            { label: '反面', value: 'BACK' },
            { label: '其他', value: 'OTHER' },
          ]"
          :disabled="disabled"
          :delay="0"
        />
        <FormKit
          v-model="image.input.purpose"
          type="text"
          :label="`图片 ${index + 1} 用途（选填）`"
          maxlength="500"
          :disabled="disabled"
          :delay="0"
        />
        <div class="qsl-flex qsl-gap-2">
          <VButton :disabled="disabled" @click="open(index)">替换图片</VButton
          ><VButton :disabled="disabled" @click="remove(index)">移出当前图片</VButton>
        </div>
      </div>
    </div>
    <VButton class="qsl-mt-3" :disabled="disabled" @click="open()">添加本人图片</VButton>
  </VCard>
  <MyImageSelector
    v-if="selecting"
    selection-help="仅列出当前账号上传的图片。选入实物后，本实例有权访问该实物的成员可查看图片。保存选入时的Halo文件名快照，不冒称上传原名。"
    @select="selected"
    @close="selecting = false"
  />
</template>
