<script setup lang="ts">
import { VAlert, VButton, VCard } from '@halo-dev/components'
import type { Attachment } from '@halo-dev/api-client'
import { utils } from '@halo-dev/ui-shared'
import { computed, ref } from 'vue'
import { useRouter } from 'vue-router'
import { writeFailure, type CallsignInstance, type RequestFailure } from '../api'
import { cardApi } from '../card-api'
import { parseQsoCapacity } from '../card-capacity'
import { cardUsageOptions } from '../card-design-usages'
import { stockQuantity } from '../stock-form'
import ImagePreview from '../components/ImagePreview.vue'
import MyImageSelector from '../components/MyImageSelector.vue'
import { createSubmission } from '../submission'
import { useUnsavedForm } from '../use-unsaved-form'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const router = useRouter()
const name = ref('')
const qsoCapacity = ref('1')
const totalQuantity = ref('')
const usages = ref({ qsl: true, eyeballOnline: false, eyeballOffline: false })
const designVersion = ref('')
const image = ref<Attachment>()
const imageSelectorVisible = ref(false)
const saving = ref(false)
const error = ref('')
const saved = ref(false)
const dirty = computed(
  () =>
    !saved.value &&
    Boolean(
      name.value ||
      totalQuantity.value ||
      qsoCapacity.value !== '1' ||
      designVersion.value ||
      image.value ||
      !usages.value.qsl ||
      usages.value.eyeballOnline ||
      usages.value.eyeballOffline,
    ),
)
const submission = createSubmission()
useUnsavedForm(dirty, saving)

async function save() {
  if (saving.value || !props.instance.permissions.p03Operate) return
  if (!name.value.trim()) {
    error.value = '请填写卡款名称。'
    return
  }
  const capacity = parseQsoCapacity(qsoCapacity.value)
  if (capacity === null) {
    error.value = '卡面容量须为正整数。'
    return
  }
  const quantity = stockQuantity(totalQuantity.value)
  if (quantity === null) {
    error.value = '请填写总数，须为非负整数。'
    return
  }
  saving.value = true
  error.value = ''
  try {
    const input = {
      name: name.value.trim(),
      qsoCapacity: capacity,
      totalQuantity: quantity,
      usages: { ...usages.value },
      designVersion: designVersion.value.trim() || null,
      enabled: true,
      imageAttachmentName: image.value?.metadata.name || null,
    }
    const result = await cardApi.createDesign(props.instance.callsignId, {
      ...input,
      requestId: submission.forBody(input),
    })
    saved.value = true
    saving.value = false
    await router.push({
      name: 'QslDesignDetail',
      params: { designId: result.cardDesignId },
      query: { callsignId: props.instance.callsignId },
    })
  } catch (cause) {
    const failure = writeFailure(cause)
    error.value = failure.message
    if (failure.forbidden) emit('access-denied', failure)
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <div class="qsl-max-w-3xl qsl-space-y-4">
    <VAlert
      v-if="!instance.permissions.p03Operate"
      :closable="false"
      type="info"
      title="当前业务无操作权限"
      description="当前账号不能新建卡款。"
    />
    <form v-else class="qsl-space-y-4" @submit.prevent="save">
      <VAlert
        v-if="error"
        :closable="false"
        type="error"
        title="卡款尚未确认保存"
        :description="error"
        role="alert"
      />
      <VCard title="新建卡款"
        ><fieldset :disabled="saving" class="qsl-space-y-4">
          <FormKit
            v-model="name"
            type="text"
            label="卡款名称 *"
            required
            maxlength="200"
            :delay="0"
          />
          <fieldset class="qsl-space-y-2">
            <legend class="qsl-text-sm qsl-font-medium">可用类型</legend>
            <FormKit
              v-for="usage in cardUsageOptions"
              :key="usage.key"
              v-model="usages[usage.key]"
              type="checkbox"
              :label="usage.label"
              :delay="0"
            />
            <p class="qsl-text-xs qsl-text-gray-500">可独立开启，也可全部关闭。</p>
          </fieldset>
          <FormKit
            v-model="qsoCapacity"
            type="text"
            inputmode="numeric"
            label="卡面容量（QSO 数） *"
            help="每张卡可包含的通联条数；容量不限制已有卡片。"
            :delay="0"
          />
          <FormKit
            v-model="totalQuantity"
            type="text"
            inputmode="numeric"
            label="总数 *"
            required
            help="填写卡款总数，可用量由总数减去已占用和申请预占得出。"
            :delay="0"
          />
          <FormKit
            v-model="designVersion"
            type="text"
            label="设计版本（可选）"
            maxlength="128"
            :delay="0"
          />
          <div class="qsl-space-y-3">
            <p class="qsl-text-sm qsl-font-medium qsl-text-gray-700">展示图（可选）</p>
            <ImagePreview
              :image="
                image
                  ? { url: utils.attachment.getUrl(image) || null, unavailableReason: null }
                  : null
              "
              :alt="name || '卡款展示图'"
            />
            <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
              <VButton :disabled="saving" @click="imageSelectorVisible = true">{{
                image ? '重新选择图片' : '选择本人图片'
              }}</VButton
              ><VButton v-if="image" :disabled="saving" @click="image = undefined"
                >移除选择</VButton
              >
            </div>
            <p class="qsl-text-xs qsl-text-gray-500">
              可保存一张展示图，也可不设置图片。移除选择不会删除 Halo 附件文件。
            </p>
          </div>
        </fieldset></VCard
      >
      <div class="qsl-flex qsl-gap-3">
        <VButton type="secondary" :loading="saving" :disabled="saving || !dirty" @click="save"
          >保存卡款</VButton
        ><VButton
          :disabled="saving"
          :route="{ name: 'QslStock', query: { callsignId: instance.callsignId } }"
          >返回库存管理</VButton
        >
      </div>
    </form>
    <MyImageSelector
      v-if="imageSelectorVisible"
      @select="(attachment) => (image = attachment)"
      @close="imageSelectorVisible = false"
    />
  </div>
</template>
