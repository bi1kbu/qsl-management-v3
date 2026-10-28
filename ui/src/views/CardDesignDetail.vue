<script setup lang="ts">
import { Dialog, Toast, VAlert, VButton, VCard, VEmpty } from '@halo-dev/components'
import type { Attachment } from '@halo-dev/api-client'
import { utils } from '@halo-dev/ui-shared'
import { computed, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { writeFailure, type CallsignInstance, type RequestFailure } from '../api'
import {
  cardApi,
  type CardBatch,
  type CardDesign,
  type DesignInventory,
  type Page,
} from '../card-api'
import { parseQsoCapacity } from '../card-capacity'
import AuditPendingNotice from '../components/AuditPendingNotice.vue'
import ImagePreview from '../components/ImagePreview.vue'
import MyImageSelector from '../components/MyImageSelector.vue'
import ListPagination from '../components/ListPagination.vue'
import RequestState from '../components/RequestState.vue'
import { createSubmission } from '../submission'
import { stockQuantity } from '../stock-form'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const designId = computed(() => String(route.params.designId))
const design = useScopedRequest<CardDesign>()
const batches = useScopedRequest<Page<CardBatch>>()
const stock = useScopedRequest<{ items: DesignInventory[] }>()
const stockItem = computed(() => stock.data.value?.items[0])
const page = ref(1)
const showDeletedBatches = ref(false)
const creating = ref(false)
const form = ref({ name: '', totalQuantity: '', initialAvailable: '' })
const editingDesign = ref(false)
const designForm = ref({
  name: '',
  qsoCapacity: '1',
  purpose: 'QSL' as CardDesign['purpose'],
  designVersion: '',
  enabled: true,
  imageAttachmentName: null as string | null,
})
const originalDesignForm = ref('')
const selectedImage = ref<Attachment>()
const imageSelectorVisible = ref(false)
const editingBatch = ref<CardBatch>()
const batchForm = ref({
  name: '',
  totalQuantity: '',
  initialAvailable: '',
  enabled: true,
  reason: '',
})
const originalBatchForm = ref('')
const saving = ref(false)
const retrying = ref('')
const error = ref('')
const designDirty = computed(
  () => editingDesign.value && JSON.stringify(designForm.value) !== originalDesignForm.value,
)
const batchDirty = computed(
  () => Boolean(editingBatch.value) && JSON.stringify(batchForm.value) !== originalBatchForm.value,
)
const dirty = computed(
  () => Object.values(form.value).some(Boolean) || designDirty.value || batchDirty.value,
)
const busy = computed(() => saving.value || Boolean(retrying.value))
const submission = createSubmission()
useUnsavedForm(dirty, busy)
const loadDesign = () => design.run(() => cardApi.design(props.instance.callsignId, designId.value))
const loadStock = () =>
  stock.run(() => cardApi.stockSummary(props.instance.callsignId, [designId.value]))
const loadBatches = () =>
  batches.run(() =>
    cardApi.batches(
      props.instance.callsignId,
      designId.value,
      page.value,
      showDeletedBatches.value ? { deleted: true } : {},
    ),
  )
watch([designId, () => props.instance.callsignId], loadDesign, { immediate: true })
watch([designId, () => props.instance.callsignId], loadStock, { immediate: true })
watch([designId, () => props.instance.callsignId, page, showDeletedBatches], loadBatches, {
  immediate: true,
})
watch([design.failure, batches.failure, stock.failure], (values) => {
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
  if (!current || current.deleted || dirty.value || creating.value || editingBatch.value) return
  designForm.value = {
    name: current.name,
    qsoCapacity: String(current.qsoCapacity),
    purpose: current.purpose,
    designVersion: current.designVersion || '',
    enabled: current.enabled,
    imageAttachmentName: current.image?.attachmentName || null,
  }
  originalDesignForm.value = JSON.stringify(designForm.value)
  selectedImage.value = undefined
  editingDesign.value = true
}

function editBatch(batch: CardBatch) {
  if (batch.deleted || dirty.value || creating.value || editingDesign.value) return
  editingBatch.value = batch
  batchForm.value = {
    name: batch.name,
    totalQuantity: String(batch.totalQuantity),
    initialAvailable: String(batch.initialAvailable),
    enabled: batch.enabled,
    reason: '',
  }
  originalBatchForm.value = JSON.stringify(batchForm.value)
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
  saving.value = true
  error.value = ''
  try {
    design.data.value = await cardApi.updateDesign(props.instance.callsignId, designId.value, {
      version: current.version,
      name: designForm.value.name.trim(),
      qsoCapacity,
      purpose: designForm.value.purpose,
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

async function saveBatchEdit() {
  const current = editingBatch.value
  if (
    !current ||
    busy.value ||
    current.deleted ||
    current.auditPending ||
    !props.instance.permissions.p03Operate
  )
    return
  const totalQuantity = stockQuantity(batchForm.value.totalQuantity)
  const initialAvailable = stockQuantity(batchForm.value.initialAvailable)
  if (
    !batchForm.value.name.trim() ||
    totalQuantity === null ||
    initialAvailable === null ||
    current.occupied > initialAvailable ||
    initialAvailable > totalQuantity
  ) {
    error.value = `请核对批次名称及数量：未释放占用 ${current.occupied} ≤ 初始可用 ≤ 批次数量，数量须为非负整数。`
    return
  }
  saving.value = true
  error.value = ''
  try {
    const result = await cardApi.updateBatch(props.instance.callsignId, current.batchId, {
      version: current.version,
      name: batchForm.value.name.trim(),
      totalQuantity,
      initialAvailable,
      enabled: batchForm.value.enabled,
      reason: batchForm.value.reason.trim() || null,
    })
    editingBatch.value = undefined
    await loadBatches()
    await loadStock()
    Toast.success(result.auditPending ? '批次已保存，审计待补记。' : '批次已保存。')
  } catch (cause) {
    failed(cause)
  } finally {
    saving.value = false
  }
}

function confirmDelete(kind: 'design' | 'batch', batch?: CardBatch) {
  const current = kind === 'design' ? design.data.value : batch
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
    title: kind === 'design' ? '软删除卡款？' : '软删除批次？',
    description: '删除后不可恢复，也不能用于新建卡片。已有卡片及未释放库存占用保持不变。',
    confirmText: '确认软删除',
    cancelText: '取消',
    showCancel: true,
    onConfirm: async () => {
      saving.value = true
      error.value = ''
      try {
        if (kind === 'design') {
          design.data.value = await cardApi.softDeleteDesign(
            props.instance.callsignId,
            designId.value,
            current.version,
          )
          await loadStock()
        } else if (batch) {
          await cardApi.softDeleteBatch(props.instance.callsignId, batch.batchId, batch.version)
          await loadBatches()
          await loadStock()
        }
        Toast.success('已软删除。')
      } catch (cause) {
        failed(cause)
      } finally {
        saving.value = false
      }
    },
  })
}

async function saveBatch() {
  if (
    busy.value ||
    !props.instance.permissions.p03Operate ||
    design.data.value?.auditPending ||
    design.data.value?.deleted
  )
    return
  const totalQuantity = stockQuantity(form.value.totalQuantity)
  const initialAvailable = stockQuantity(form.value.initialAvailable)
  if (
    !form.value.name.trim() ||
    totalQuantity === null ||
    initialAvailable === null ||
    initialAvailable > totalQuantity
  ) {
    error.value = '请填写批次名称；初始可用不能超过批次数量，数量须为非负整数。'
    return
  }
  saving.value = true
  error.value = ''
  try {
    const input = {
      cardDesignId: designId.value,
      name: form.value.name,
      totalQuantity,
      initialAvailable,
    }
    const result = await cardApi.createBatch(props.instance.callsignId, {
      ...input,
      requestId: submission.forBody(input),
    })
    form.value = { name: '', totalQuantity: '', initialAvailable: '' }
    submission.reset()
    creating.value = false
    page.value = 1
    await loadBatches()
    await loadStock()
    Toast.success(result.auditPending ? '批次已保存，审计待补记。' : '印刷批次已保存。')
  } catch (cause) {
    failed(cause)
  } finally {
    saving.value = false
  }
}

function cancelCreateBatch() {
  if (busy.value) return
  form.value = { name: '', totalQuantity: '', initialAvailable: '' }
  submission.reset()
  creating.value = false
}

function clearDesignImage() {
  designForm.value.imageAttachmentName = null
  selectedImage.value = undefined
}

function chooseDesignImage(attachment: Attachment) {
  selectedImage.value = attachment
  designForm.value.imageAttachmentName = attachment.metadata.name
}

function toggleDeletedBatches() {
  showDeletedBatches.value = !showDeletedBatches.value
  page.value = 1
}

function reloadCurrent() {
  if (busy.value) return
  const reload = async () => {
    editingDesign.value = false
    editingBatch.value = undefined
    cancelCreateBatch()
    error.value = ''
    await Promise.all([loadDesign(), loadBatches(), loadStock()])
  }
  if (!dirty.value) {
    void reload()
    return
  }
  Dialog.warning({
    title: '放弃未保存修改并重新读取？',
    description: '重新读取卡款和批次最新状态后，可按当前版本重新填写。',
    confirmText: '放弃并重新读取',
    cancelText: '继续编辑',
    showCancel: true,
    onConfirm: reload,
  })
}

async function retryAudit(batchId?: string) {
  if (busy.value || !props.instance.permissions.p03AuditRecovery) return
  retrying.value = batchId || 'design'
  error.value = ''
  try {
    if (batchId) {
      await cardApi.retryBatchAudit(props.instance.callsignId, batchId)
      await loadBatches()
      await loadStock()
    } else {
      design.data.value = await cardApi.retryDesignAudit(props.instance.callsignId, designId.value)
      await loadStock()
    }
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
              :disabled="
                busy || dirty || creating || Boolean(editingBatch) || design.data.value.auditPending
              "
              @click="editDesign"
              >编辑卡款</VButton
            >
            <VButton
              v-if="instance.permissions.p03Manage"
              size="sm"
              :disabled="
                busy || dirty || creating || Boolean(editingBatch) || design.data.value.auditPending
              "
              @click="confirmDelete('design')"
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
          每张卡最多 {{ design.data.value.qsoCapacity }} 条 QSO · 用途：{{
            design.data.value.purpose === 'EYEBALL'
              ? '眼球'
              : design.data.value.purpose === 'BOTH'
                ? '兼用'
                : 'QSL'
          }}
          · 设计版本：{{ design.data.value.designVersion || '未填写' }} ·
          {{
            design.data.value.deleted ? '已删除' : design.data.value.enabled ? '已上架' : '已下架'
          }}
        </p>
        <p class="qsl-mt-1 qsl-text-xs qsl-text-gray-500">
          用途和上下架只影响新建卡片，已有卡片继续办理。
        </p>
        <p v-if="stockItem" class="qsl-mt-2 qsl-text-sm qsl-text-gray-700">
          可用于新建：{{ stockItem.creatable }}
          <span v-if="stockItem.anomaly" class="qsl-text-red-600">
            · 库存异常，请在下方批次详情核对</span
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
          <FormKit
            v-model="designForm.purpose"
            type="select"
            label="用途 *"
            :options="[
              { label: 'QSL', value: 'QSL' },
              { label: '眼球', value: 'EYEBALL' },
              { label: '兼用', value: 'BOTH' },
            ]"
            :delay="0"
          />
          <FormKit
            v-model="designForm.qsoCapacity"
            type="text"
            inputmode="numeric"
            label="卡面容量（QSO 数） *"
            help="只影响新建卡片；已有卡片保留原内容。"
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
            label="上架（允许新建卡片）"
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
          <p class="qsl-text-xs qsl-text-gray-500">
            更换展示图只影响新建卡片，旧卡片图片保留。移除引用不会删除 Halo 附件。
          </p>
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
      <VCard title="印刷批次与派生库存" :body-class="['!qsl-p-0']">
        <template #actions
          ><div class="qsl-flex qsl-gap-2">
            <VButton
              v-if="
                instance.permissions.p03Manage ||
                (instance.blocked && instance.permissions.readAudit)
              "
              size="sm"
              :disabled="busy || dirty || creating || editingDesign || Boolean(editingBatch)"
              @click="toggleDeletedBatches"
              >{{ showDeletedBatches ? '查看现有批次' : '查看已删除' }}</VButton
            ><VButton
              v-if="instance.permissions.p03Operate && !creating"
              type="secondary"
              size="sm"
              :disabled="
                busy ||
                dirty ||
                editingDesign ||
                Boolean(editingBatch) ||
                design.data.value.auditPending ||
                design.data.value.deleted
              "
              @click="creating = true"
              >新建批次</VButton
            >
          </div></template
        >
        <RequestState
          :loading="batches.loading.value"
          :failure="batches.failure.value"
          @retry="loadBatches"
        />
        <template v-if="batches.data.value">
          <VEmpty
            v-if="!batches.data.value.items.length"
            :title="showDeletedBatches ? '此页没有已删除批次' : '此页没有印刷批次'"
            :message="
              showDeletedBatches
                ? '已删除批次不能恢复，历史库存和卡片保留。'
                : '登记批次数量与人工核定的初始可用库存后，即可使用本卡款创建卡片。'
            "
          />
          <div v-else class="qsl-overflow-x-auto">
            <table class="qsl-w-full qsl-min-w-[700px] qsl-text-left qsl-text-xs">
              <thead class="qsl-border-b qsl-border-gray-100 qsl-bg-gray-50 qsl-text-gray-500">
                <tr>
                  <th class="qsl-px-4 qsl-py-3 qsl-font-medium">批次</th>
                  <th class="qsl-px-4 qsl-py-3 qsl-font-medium">批次数量</th>
                  <th class="qsl-px-4 qsl-py-3 qsl-font-medium">初始可用</th>
                  <th class="qsl-px-4 qsl-py-3 qsl-font-medium">
                    占用（QSL / 线上眼球 / 线下眼球 / 合计）
                  </th>
                  <th class="qsl-px-4 qsl-py-3 qsl-font-medium">当前可用</th>
                  <th class="qsl-px-4 qsl-py-3 qsl-font-medium">状态</th>
                  <th class="qsl-px-4 qsl-py-3 qsl-font-medium">操作</th>
                </tr>
              </thead>
              <tbody class="qsl-divide-y qsl-divide-gray-100 qsl-text-gray-700">
                <tr v-for="batch in batches.data.value.items" :key="batch.batchId">
                  <td class="qsl-px-4 qsl-py-3">
                    <strong class="qsl-font-medium">{{ batch.name }}</strong>
                    <p class="qsl-mt-1 qsl-break-all qsl-text-gray-500">{{ batch.batchId }}</p>
                  </td>
                  <td class="qsl-px-4 qsl-py-3 qsl-tabular-nums">{{ batch.totalQuantity }}</td>
                  <td class="qsl-px-4 qsl-py-3 qsl-tabular-nums">{{ batch.initialAvailable }}</td>
                  <td class="qsl-px-4 qsl-py-3 qsl-tabular-nums">
                    {{ batch.qslOccupied }} / {{ batch.onlineEyeballOccupied }} /
                    {{ batch.offlineEyeballOccupied }} /
                    {{ batch.occupied }}
                  </td>
                  <td
                    class="qsl-px-4 qsl-py-3 qsl-tabular-nums"
                    :class="{ 'qsl-text-red-600': batch.anomaly }"
                  >
                    {{ batch.available }}
                  </td>
                  <td class="qsl-px-4 qsl-py-3">
                    <p v-if="batch.deleted">已删除</p>
                    <p v-else-if="!batch.enabled">已禁用</p>
                    <p v-else-if="batch.anomaly" class="qsl-text-red-600">库存异常，暂停建卡</p>
                    <p v-else>{{ batch.available > 0 ? '可用' : '无可用库存' }}</p>
                    <template v-if="batch.auditPending"
                      ><p class="qsl-my-2 qsl-text-amber-700">审计待补记</p>
                      <VButton
                        v-if="instance.permissions.p03AuditRecovery"
                        size="sm"
                        :disabled="busy"
                        :loading="retrying === batch.batchId"
                        @click="retryAudit(batch.batchId)"
                        >补记审计</VButton
                      ></template
                    >
                  </td>
                  <td class="qsl-px-4 qsl-py-3">
                    <div v-if="!batch.deleted" class="qsl-flex qsl-gap-2">
                      <VButton
                        v-if="instance.permissions.p03Operate"
                        size="sm"
                        :disabled="busy || dirty || creating || editingDesign || batch.auditPending"
                        @click="editBatch(batch)"
                        >编辑</VButton
                      ><VButton
                        v-if="instance.permissions.p03Manage"
                        size="sm"
                        :disabled="busy || dirty || creating || editingDesign || batch.auditPending"
                        @click="confirmDelete('batch', batch)"
                        >软删除</VButton
                      >
                    </div>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </template>
        <template #footer
          ><div class="qsl-space-y-3">
            <p class="qsl-text-xs qsl-text-gray-500">
              当前可用 = 初始可用 − 未释放卡片占用。软删除的未释放卡片仍计入占用。
            </p>
            <ListPagination
              v-if="batches.data.value"
              :page="page"
              :size="batches.data.value.size"
              :total="batches.data.value.total"
              :disabled="busy"
              @change="(value) => (page = value)"
            /></div
        ></template>
      </VCard>
      <VCard
        v-if="editingBatch && !editingBatch.deleted"
        :title="`编辑批次 · ${editingBatch.name}`"
      >
        <fieldset :disabled="busy || editingBatch.auditPending" class="qsl-space-y-4">
          <FormKit
            v-model="batchForm.name"
            type="text"
            label="批次名称 *"
            required
            maxlength="200"
            :delay="0"
          />
          <div class="qsl-grid qsl-gap-4 sm:qsl-grid-cols-2">
            <FormKit
              v-model="batchForm.totalQuantity"
              type="text"
              inputmode="numeric"
              label="批次数量 *"
              required
              :delay="0"
            />
            <FormKit
              v-model="batchForm.initialAvailable"
              type="text"
              inputmode="numeric"
              label="初始可用库存 *"
              required
              :delay="0"
            />
          </div>
          <FormKit
            v-model="batchForm.enabled"
            type="checkbox"
            label="启用（允许新建卡片）"
            :delay="0"
          />
          <FormKit
            v-model="batchForm.reason"
            type="textarea"
            label="调整原因（可选）"
            maxlength="500"
            :delay="0"
          />
          <p class="qsl-text-xs qsl-text-gray-600">
            保存时必须满足：未释放占用 {{ editingBatch.occupied }} ≤ 初始可用 ≤
            批次数量。数量调整不会释放已占用卡片；软删除的未释放卡片仍计入占用。
          </p>
        </fieldset>
        <template #footer
          ><div class="qsl-flex qsl-gap-2">
            <VButton
              type="secondary"
              :loading="saving"
              :disabled="busy || !batchDirty || editingBatch.auditPending"
              @click="saveBatchEdit"
              >保存批次</VButton
            ><VButton :disabled="busy" @click="editingBatch = undefined">取消编辑</VButton>
          </div></template
        >
      </VCard>
      <form
        v-if="creating && instance.permissions.p03Operate && !design.data.value.deleted"
        class="qsl-max-w-3xl qsl-space-y-4"
        @submit.prevent="saveBatch"
      >
        <VCard title="新建印刷批次"
          ><fieldset :disabled="busy" class="qsl-space-y-4">
            <FormKit
              v-model="form.name"
              type="text"
              label="批次名称 *"
              required
              maxlength="200"
              :delay="0"
            />
            <div class="qsl-grid qsl-gap-4 sm:qsl-grid-cols-2">
              <FormKit
                v-model="form.totalQuantity"
                type="text"
                inputmode="numeric"
                label="批次数量 *"
                required
                :delay="0"
              /><FormKit
                v-model="form.initialAvailable"
                type="text"
                inputmode="numeric"
                label="初始可用库存 *"
                required
                :delay="0"
              />
            </div>
            <p class="qsl-text-xs qsl-text-gray-500">
              新批次默认启用。按实际印刷数量登记批次数量，人工核定尚可用的空白卡；初始可用库存不应超过批次数量。
            </p>
          </fieldset></VCard
        >
        <div class="qsl-flex qsl-gap-2">
          <VButton
            type="secondary"
            :loading="saving"
            :disabled="busy || !dirty || design.data.value.auditPending"
            @click="saveBatch"
            >保存批次</VButton
          ><VButton :disabled="busy" @click="cancelCreateBatch">取消</VButton>
        </div>
      </form>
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
