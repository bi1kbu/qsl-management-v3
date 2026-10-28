<script setup lang="ts">
import { ucApiClient, type Attachment, type AttachmentList } from '@halo-dev/api-client'
import { VAlert, VButton, VEmpty, VModal } from '@halo-dev/components'
import { utils } from '@halo-dev/ui-shared'
import { computed, onMounted, ref, watch } from 'vue'
import ImagePreview from './ImagePreview.vue'
import ListPagination from './ListPagination.vue'
import RequestState from './RequestState.vue'
import { useScopedRequest } from '../use-scoped-request'

withDefaults(defineProps<{ selectionHelp?: string }>(), {
  selectionHelp: '仅列出当前账号上传的图片。选入卡款后，本实例有权访问的成员可查看该图片。',
})

const emit = defineEmits<{ select: [attachment: Attachment]; close: [] }>()
const page = ref(1)
const uploadVisible = ref(false)
const uploadError = ref('')
const selected = ref<Attachment>()
const { data, loading, failure, run } = useScopedRequest<AttachmentList>()
const attachmentFailure = computed(() =>
  failure.value?.forbidden
    ? { ...failure.value, message: '当前账号无权读取本人附件，请联系站点管理员检查附件权限。' }
    : failure.value,
)
const selectedUrl = computed(() =>
  selected.value ? utils.attachment.getUrl(selected.value) : undefined,
)
const load = async () => {
  const result = await run(
    async () =>
      (
        await ucApiClient.storage.attachment.listMyAttachments({
          page: page.value,
          size: 20,
          accepts: ['image/*'],
          sort: ['metadata.creationTimestamp,desc'],
        })
      ).data,
  )
  const updatedSelection = result?.items.find(
    (item) => item.metadata.name === selected.value?.metadata.name,
  )
  if (updatedSelection) selected.value = updatedSelection
}
onMounted(load)
watch(page, load)

async function uploaded(response: { body?: Attachment }) {
  uploadError.value = ''
  if (response.body) selected.value = response.body
  page.value = 1
  await load()
}

function confirm() {
  if (!selected.value || !selectedUrl.value) return
  emit('select', selected.value)
  emit('close')
}
</script>

<template>
  <VModal
    title="选择我的图片"
    :width="960"
    height="calc(100vh - 40px)"
    :mount-to-body="true"
    :layer-closable="false"
    @close="$emit('close')"
  >
    <div class="qsl-space-y-4">
      <p class="qsl-text-xs qsl-text-gray-500">
        {{ selectionHelp }}
      </p>
      <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
        <VButton @click="uploadVisible = !uploadVisible">{{
          uploadVisible ? '收起上传' : '上传图片'
        }}</VButton
        ><VButton :disabled="loading" @click="load">刷新我的图片</VButton>
      </div>
      <VAlert
        v-if="uploadError"
        :closable="false"
        type="error"
        title="请核对上传结果"
        :description="uploadError"
        role="alert"
      />
      <UppyUpload
        v-if="uploadVisible"
        endpoint="/apis/uc.api.storage.halo.run/v1alpha1/attachments/-/upload"
        :restrictions="{ allowedFileTypes: ['image/*'], maxNumberOfFiles: 1 }"
        width="100%"
        height="360px"
        :done-button-handler="
          () => {
            uploadVisible = false
            load()
          }
        "
        @uploaded="uploaded"
        @error="
          uploadError =
            '上传结果未确认。请先刷新我的图片核对；若上传配置尚未完成，请联系站点管理员配置用户中心附件存储策略。'
        "
      />
      <RequestState :loading="loading" :failure="attachmentFailure" @retry="load" />
      <template v-if="data">
        <VEmpty
          v-if="!data.items.length"
          title="此页没有本人图片"
          message="可上传一张图片，或切换页码查看已有图片。"
        />
        <div v-else class="qsl-grid qsl-grid-cols-1 qsl-gap-4 sm:qsl-grid-cols-3">
          <div
            v-for="attachment in data.items"
            :key="attachment.metadata.name"
            class="qsl-min-w-0 qsl-space-y-2 qsl-rounded qsl-border qsl-p-3"
            :class="
              selected?.metadata.name === attachment.metadata.name
                ? 'qsl-border-gray-700 qsl-bg-gray-50'
                : 'qsl-border-gray-200'
            "
          >
            <label class="qsl-flex qsl-items-start qsl-gap-2 qsl-text-sm qsl-text-gray-700"
              ><input
                type="radio"
                name="qsl-image-attachment"
                :checked="selected?.metadata.name === attachment.metadata.name"
                @change="selected = attachment"
              /><span class="qsl-break-all">{{
                attachment.spec.displayName || attachment.metadata.name
              }}</span></label
            >
            <ImagePreview
              :image="{ url: utils.attachment.getUrl(attachment) || null, unavailableReason: null }"
              :alt="attachment.spec.displayName || '附件图片'"
            />
          </div>
        </div>
        <ListPagination
          :page="page"
          :size="20"
          :total="data.total"
          @change="(value) => (page = value)"
        />
      </template>
      <p v-if="selected" class="qsl-break-all qsl-text-xs qsl-text-gray-600">
        已选：{{ selected.spec.displayName || selected.metadata.name
        }}<span v-if="!selectedUrl"> · 图片链接尚未就绪，请刷新后再确认。</span>
      </p>
    </div>
    <template #footer
      ><div class="qsl-flex qsl-gap-3">
        <VButton type="secondary" :disabled="!selected || !selectedUrl" @click="confirm"
          >使用这张图片</VButton
        ><VButton @click="$emit('close')">取消</VButton>
      </div></template
    >
  </VModal>
</template>
