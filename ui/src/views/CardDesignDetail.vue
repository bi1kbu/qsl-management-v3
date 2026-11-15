<script setup lang="ts">
import { Dialog, Toast, VAlert, VButton, VCard } from '@halo-dev/components'
import type { Attachment } from '@halo-dev/api-client'
import { utils } from '@halo-dev/ui-shared'
import { computed, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { writeFailure, type CallsignInstance, type RequestFailure } from '../api'
import { cardApi, type CardDesign, type DesignInventory } from '../card-api'
import { parseQsoCapacity } from '../card-capacity'
import { cardUsageLabel, cardUsageOptions } from '../card-design-usages'
import AuditPendingNotice from '../components/AuditPendingNotice.vue'
import ImagePreview from '../components/ImagePreview.vue'
import MyImageSelector from '../components/MyImageSelector.vue'
import RequestState from '../components/RequestState.vue'
import { stockQuantity } from '../stock-form'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const designId = computed(() => String(route.params.designId))
const design = useScopedRequest<CardDesign>()
const stock = useScopedRequest<DesignInventory>()
const stockItem = computed(() => stock.data.value)
const editingDesign = ref(false)
const designForm = ref({
  name: '',
  qsoCapacity: '1',
  totalQuantity: '',
  usages: { qsl: true, eyeballOnline: false, eyeballOffline: false },
  designVersion: '',
  enabled: true,
  imageAttachmentName: null as string | null,
})
const originalDesignForm = ref('')
const selectedImage = ref<Attachment>()
const imageSelectorVisible = ref(false)
const saving = ref(false)
const retrying = ref('')
const error = ref('')
const designDirty = computed(
  () => editingDesign.value && JSON.stringify(designForm.value) !== originalDesignForm.value,
)
const dirty = designDirty
const busy = computed(() => saving.value || Boolean(retrying.value))
useUnsavedForm(dirty, busy)
const loadDesign = () => design.run(() => cardApi.design(props.instance.callsignId, designId.value))
const loadStock = () =>
  stock.run(() => cardApi.designInventory(props.instance.callsignId, designId.value))
watch([designId, () => props.instance.callsignId], loadDesign, { immediate: true })
watch([designId, () => props.instance.callsignId], loadStock, { immediate: true })
watch([design.failure, stock.failure], (values) => {
  for (const value of values) {
    if (value?.forbidden) emit('access-denied', value)
  }
})

function failed(cause: unknown) {
  stock.clear()
  const failure = writeFailure(cause)
  error.value = failure.message
  if (failure.forbidden) emit('access-denied', failure)
}

function editDesign() {
  const current = design.data.value
  if (!current || current.deleted || dirty.value) return
  designForm.value = {
    name: current.name,
    qsoCapacity: String(current.qsoCapacity),
    totalQuantity: String(current.totalQuantity),
    usages: { ...current.usages },
    designVersion: current.designVersion || '',
    enabled: current.enabled,
    imageAttachmentName: current.image?.attachmentName || null,
  }
  originalDesignForm.value = JSON.stringify(designForm.value)
  selectedImage.value = undefined
  editingDesign.value = true
}

async function saveDesign() {
  const current = design.data.value
  if (
    !current ||
    !editingDesign.value ||
    busy.value ||
    current.deleted ||
    current.auditPending ||
    !props.instance.permissions.p03Operate
  )
    return
  if (!designForm.value.name.trim()) {
    error.value = '请填写卡款名称。'
    return
  }
  const qsoCapacity = parseQsoCapacity(designForm.value.qsoCapacity)
  if (qsoCapacity === null) {
    error.value = '卡面容量须为正整数。'
    return
  }
  const totalQuantity = stockQuantity(designForm.value.totalQuantity)
  if (totalQuantity === null) {
    error.value = '请填写总数，须为非负整数。'
    return
  }
  saving.value = true
  error.value = ''
  try {
    design.data.value = await cardApi.updateDesign(props.instance.callsignId, designId.value, {
      version: current.version,
      name: designForm.value.name.trim(),
      qsoCapacity,
      totalQuantity,
      usages: { ...designForm.value.usages },
      designVersion: designForm.value.designVersion.trim() || null,
      enabled: designForm.value.enabled,
      imageAttachmentName: designForm.value.imageAttachmentName,
    })
    editingDesign.value = false
    selectedImage.value = undefined
    await loadStock()
    Toast.success(design.data.value.auditPending ? '卡款已保存，审计待补记。' : '卡款已保存。')
  } catch (cause) {
    failed(cause)
  } finally {
    saving.value = false
  }
}

function confirmDelete() {
  const current = design.data.value
  if (
    !current ||
    current.deleted ||
    current.auditPending ||
    busy.value ||
    dirty.value ||
    !props.instance.permissions.p03Manage
  )
    return
  Dialog.warning({
    title: '软删除卡款？',
    description: '删除后不可恢复，也不能用于新建卡片。已有卡片及未释放库存占用保持不变。',
    confirmText: '确认软删除',
    confirmType: 'danger',
    cancelText: '取消',
    showCancel: true,
    onConfirm: async () => {
      saving.value = true
      error.value = ''
      try {
        design.data.value = await cardApi.softDeleteDesign(
          props.instance.callsignId,
          designId.value,
          current.version,
        )
        await loadStock()
        Toast.success('已软删除。')
      } catch (cause) {
        failed(cause)
      } finally {
        saving.value = false
      }
    },
  })
}

function clearDesignImage() {
  designForm.value.imageAttachmentName = null
  selectedImage.value = undefined
}

function chooseDesignImage(attachment: Attachment) {
  selectedImage.value = attachment
  designForm.value.imageAttachmentName = attachment.metadata.name
}

function reloadCurrent() {
  if (busy.value) return
  const reload = async () => {
    editingDesign.value = false
    error.value = ''
    await Promise.all([loadDesign(), loadStock()])
  }
  if (!dirty.value) {
    void reload()
    return
  }
  Dialog.warning({
    title: '放弃未保存修改并重新读取？',
    description: '重新读取卡款最新状态后，可按当前版本重新填写。',
    confirmText: '放弃并重新读取',
    cancelText: '继续编辑',
    showCancel: true,
    onConfirm: reload,
  })
}

async function retryAudit() {
  if (busy.value || !props.instance.permissions.p03AuditRecovery) return
  retrying.value = 'design'
  error.value = ''
  try {
    design.data.value = await cardApi.retryDesignAudit(props.instance.callsignId, designId.value)
    await loadStock()
    Toast.success('审计已补记。')
  } catch (cause) {
    failed(cause)
  } finally {
    retrying.value = ''
  }
}
</script>

<template>
  <div class="qsl-space-y-4">
    <RequestState
      :loading="design.loading.value"
      :failure="design.failure.value"
      @retry="loadDesign"
    />
    <RequestState
      :loading="stock.loading.value"
      :failure="stock.failure.value"
      @retry="loadStock"
    />
    <VAlert
      v-if="error"
      :closable="false"
      type="error"
      title="请核对处理结果"
      :description="error"
      role="alert"
    />
    <VButton v-if="error" size="sm" :disabled="busy" @click="reloadCurrent"
      >重新读取当前记录</VButton
    >
    <template v-if="design.data.value">
      <AuditPendingNotice
        :pending="design.data.value.auditPending"
        :retrying="retrying === 'design'"
        :can-retry="instance.permissions.p03AuditRecovery && !saving"
        @retry="retryAudit()"
      />
      <VCard :title="design.data.value.name">
        <template #actions>
          <div v-if="!design.data.value.deleted" class="qsl-flex qsl-gap-2">
            <VButton
              v-if="instance.permissions.p03Operate && !editingDesign"
              size="sm"
              type="secondary"
              :disabled="busy || dirty || design.data.value.auditPending"
              @click="editDesign"
              >编辑卡款</VButton
            >
            <VButton
              v-if="instance.permissions.p03Manage"
              type="danger"
              size="sm"
              :disabled="busy || dirty || design.data.value.auditPending"
              @click="confirmDelete()"
              >软删除</VButton
            >
          </div>
        </template>
        <ImagePreview
          :image="design.data.value.image"
          :alt="design.data.value.name"
          class="qsl-mb-4"
        />
        <p class="qsl-break-all qsl-text-xs qsl-text-gray-500">卡款 ID：{{ designId }}</p>
        <p class="qsl-mt-2 qsl-text-sm qsl-text-gray-700">
          每张卡最多 {{ design.data.value.qsoCapacity }} 条 QSO · 可用类型：{{
            cardUsageLabel(design.data.value.usages)
          }}
          · 设计版本：{{ design.data.value.designVersion || '未填写' }} ·
          {{
            design.data.value.deleted ? '已删除' : design.data.value.enabled ? '已上架' : '已下架'
          }}
        </p>
        <p v-if="stockItem" class="qsl-mt-2 qsl-text-sm qsl-text-gray-700">
          总数 {{ stockItem.totalQuantity }} · 已占用 {{ stockItem.occupied }} · 申请预占
          {{ stockItem.reserved }} · 可用 {{ stockItem.available }} · 可用于新建
          {{ stockItem.creatable }}
          <span class="qsl-block qsl-mt-1 qsl-text-xs qsl-text-gray-500">
            占用分项：QSL {{ stockItem.qslOccupied }} / 线上眼球
            {{ stockItem.onlineEyeballOccupied }} / 线下眼球 {{ stockItem.offlineEyeballOccupied }}
          </span>
          <span v-if="stockItem.anomaly" class="qsl-text-red-600">
            · 库存异常，请核对总数及占用</span
          >
        </p>
      </VCard>
      <VCard v-if="editingDesign && !design.data.value.deleted" title="编辑卡款">
        <fieldset :disabled="busy || design.data.value.auditPending" class="qsl-space-y-4">
          <FormKit
            v-model="designForm.name"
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
              v-model="designForm.usages[usage.key]"
              type="checkbox"
              :label="usage.label"
              :delay="0"
            />
            <p class="qsl-text-xs qsl-text-gray-500">
              可独立开启，也可全部关闭；上架状态单独设置。
            </p>
          </fieldset>
          <FormKit
            v-model="designForm.qsoCapacity"
            type="text"
            inputmode="numeric"
            label="卡面容量（QSO 数） *"
            help="只影响新建卡片；已有卡片保留原内容。"
            :delay="0"
          />
          <FormKit
            v-model="designForm.totalQuantity"
            type="text"
            inputmode="numeric"
            label="总数 *"
            required
            help="可用量 = 总数 − 已占用 − 申请预占。"
            :delay="0"
          />
          <FormKit
            v-model="designForm.designVersion"
            type="text"
            label="设计版本（可选）"
            maxlength="128"
            :delay="0"
          />
          <FormKit
            v-model="designForm.enabled"
            type="checkbox"
            label="上架（供已开启的类型使用）"
            :delay="0"
          />
          <p class="qsl-text-sm qsl-font-medium qsl-text-gray-700">展示图</p>
          <ImagePreview
            :image="
              selectedImage
                ? { url: utils.attachment.getUrl(selectedImage) || null, unavailableReason: null }
                : designForm.imageAttachmentName
                  ? design.data.value.image
                  : null
            "
            :alt="designForm.name"
          />
          <div class="qsl-flex qsl-gap-2">
            <VButton :disabled="busy" @click="imageSelectorVisible = true">选择本人图片</VButton>
            <VButton
              v-if="designForm.imageAttachmentName"
              :disabled="busy"
              @click="clearDesignImage"
              >移除展示图</VButton
            >
          </div>
          <p class="qsl-text-xs qsl-text-gray-500">移除引用不会删除 Halo 附件。</p>
        </fieldset>
        <template #footer
          ><div class="qsl-flex qsl-gap-2">
            <VButton
              type="secondary"
              :loading="saving"
              :disabled="busy || !designDirty || design.data.value.auditPending"
              @click="saveDesign"
              >保存卡款</VButton
            ><VButton :disabled="busy" @click="editingDesign = false">取消编辑</VButton>
          </div></template
        >
      </VCard>
    </template>
    <VButton
      :disabled="busy"
      :route="{ name: 'QslStock', query: { callsignId: instance.callsignId } }"
      >返回库存管理</VButton
    >
    <MyImageSelector
      v-if="imageSelectorVisible"
      @select="chooseDesignImage"
      @close="imageSelectorVisible = false"
    />
  </div>
</template>
