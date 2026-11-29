<script setup lang="ts">
import { VAlert } from '@halo-dev/components'
import type { EqslTaskItem } from '../eqsl-delivery-api'
import type { RequestFailure } from '../request-failure'
import ImagePreview from './ImagePreview.vue'
import RequestState from './RequestState.vue'

defineProps<{
  item: EqslTaskItem
  isBuild: boolean
  loading: boolean
  failure?: RequestFailure
  previewUrl: string
}>()
defineEmits<{ retry: [] }>()
</script>

<template>
  <div class="qsl-space-y-3 qsl-rounded qsl-border qsl-border-gray-100 qsl-p-3">
    <p class="qsl-text-xs qsl-text-gray-500">
      卡图：{{ item.imageTemplateName
      }}<span v-if="item.mailTemplateName"> · 邮件：{{ item.mailTemplateName }}</span>
    </p>
    <VAlert
      v-if="item.missingFields.length"
      :closable="false"
      type="warning"
      title="通联变量缺项"
      :description="item.missingFields.join('、')"
    />
    <template v-if="!isBuild">
      <p class="qsl-break-words qsl-font-medium">{{ item.subject }}</p>
      <p class="qsl-whitespace-pre-wrap qsl-break-words qsl-text-sm">
        {{ item.body || '（正文为空）' }}
      </p>
    </template>
    <ImagePreview v-if="item.image" :image="item.image" alt="本次电子卡图片" />
    <template v-else>
      <RequestState :loading="loading" :failure="failure" @retry="$emit('retry')" />
      <ImagePreview
        v-if="previewUrl"
        :image="{ url: previewUrl, unavailableReason: null }"
        alt="待确认电子卡预览"
      />
    </template>
  </div>
</template>
