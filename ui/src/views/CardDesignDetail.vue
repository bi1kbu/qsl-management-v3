<script setup lang="ts">
import { Toast, VAlert, VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { writeFailure, type CallsignInstance, type RequestFailure } from '../api'
import { cardApi, type CardBatch, type CardDesign, type Page } from '../card-api'
import AuditPendingNotice from '../components/AuditPendingNotice.vue'
import ImagePreview from '../components/ImagePreview.vue'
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
const page = ref(1)
const creating = ref(false)
const form = ref({ name: '', totalQuantity: '', initialAvailable: '' })
const saving = ref(false)
const retrying = ref('')
const error = ref('')
const dirty = computed(() => Object.values(form.value).some(Boolean))
const busy = computed(() => saving.value || Boolean(retrying.value))
const submission = createSubmission()
useUnsavedForm(dirty, busy)
const loadDesign = () => design.run(() => cardApi.design(props.instance.callsignId, designId.value))
const loadBatches = () =>
  batches.run(() => cardApi.batches(props.instance.callsignId, designId.value, page.value))
watch(designId, loadDesign, { immediate: true })
watch([designId, page], loadBatches, { immediate: true })
watch([design.failure, batches.failure], (values) => {
  for (const value of values) {
    if (value?.forbidden) emit('access-denied', value)
  }
})

function failed(cause: unknown) {
  const failure = writeFailure(cause)
  error.value = failure.message
  if (failure.forbidden) emit('access-denied', failure)
}

async function saveBatch() {
  if (busy.value || !props.instance.permissions.p03Operate || design.data.value?.auditPending)
    return
  const totalQuantity = stockQuantity(form.value.totalQuantity)
  const initialAvailable = stockQuantity(form.value.initialAvailable)
  if (!form.value.name.trim() || totalQuantity === null || initialAvailable === null) {
    error.value = '请填写批次名称；数量须为 0–9007199254740991 的整数，不能含小数或指数。'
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
    Toast.success(result.auditPending ? '批次已保存，审计待补记。' : '印刷批次已保存。')
  } catch (cause) {
    failed(cause)
  } finally {
    saving.value = false
  }
}

async function retryAudit(batchId?: string) {
  if (busy.value || !props.instance.permissions.p03AuditRecovery) return
  retrying.value = batchId || 'design'
  error.value = ''
  try {
    if (batchId) {
      await cardApi.retryBatchAudit(props.instance.callsignId, batchId)
      await loadBatches()
    } else {
      design.data.value = await cardApi.retryDesignAudit(props.instance.callsignId, designId.value)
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
    <VAlert
      v-if="error"
      :closable="false"
      type="error"
      title="请核对处理结果"
      :description="error"
      role="alert"
    />
    <template v-if="design.data.value">
      <AuditPendingNotice
        :pending="design.data.value.auditPending"
        :retrying="retrying === 'design'"
        :can-retry="instance.permissions.p03AuditRecovery && !saving"
        @retry="retryAudit()"
      />
      <VCard :title="design.data.value.name">
        <ImagePreview
          :image="design.data.value.image"
          :alt="design.data.value.name"
          class="qsl-mb-4"
        />
        <p class="qsl-break-all qsl-text-xs qsl-text-gray-500">卡款 ID：{{ designId }}</p>
      </VCard>
      <VCard title="印刷批次与派生库存" :body-class="['!qsl-p-0']">
        <template #actions
          ><VButton
            v-if="instance.permissions.p03Operate && !creating"
            type="secondary"
            size="sm"
            :disabled="busy || design.data.value.auditPending"
            @click="creating = true"
            >新建批次</VButton
          ></template
        >
        <RequestState
          :loading="batches.loading.value"
          :failure="batches.failure.value"
          @retry="loadBatches"
        />
        <template v-if="batches.data.value">
          <VEmpty
            v-if="!batches.data.value.items.length"
            title="此页没有印刷批次"
            message="登记批次数量与人工核定的初始可用库存后，即可使用本卡款创建卡片。"
          />
          <div v-else class="qsl-overflow-x-auto">
            <table class="qsl-w-full qsl-min-w-[700px] qsl-text-left qsl-text-xs">
              <thead class="qsl-border-b qsl-border-gray-100 qsl-bg-gray-50 qsl-text-gray-500">
                <tr>
                  <th class="qsl-px-4 qsl-py-3 qsl-font-medium">批次</th>
                  <th class="qsl-px-4 qsl-py-3 qsl-font-medium">批次数量</th>
                  <th class="qsl-px-4 qsl-py-3 qsl-font-medium">初始可用</th>
                  <th class="qsl-px-4 qsl-py-3 qsl-font-medium">未释放占用</th>
                  <th class="qsl-px-4 qsl-py-3 qsl-font-medium">当前可用</th>
                  <th class="qsl-px-4 qsl-py-3 qsl-font-medium">状态</th>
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
                  <td class="qsl-px-4 qsl-py-3 qsl-tabular-nums">{{ batch.occupied }}</td>
                  <td
                    class="qsl-px-4 qsl-py-3 qsl-tabular-nums"
                    :class="{ 'qsl-text-red-600': batch.anomaly }"
                  >
                    {{ batch.available }}
                  </td>
                  <td class="qsl-px-4 qsl-py-3">
                    <p v-if="batch.anomaly" class="qsl-text-red-600">库存异常，暂停建卡</p>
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
      <form
        v-if="creating && instance.permissions.p03Operate"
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
              按实际印刷数量登记批次数量，人工核定尚可用的空白卡；初始可用库存不应超过批次数量。
            </p>
          </fieldset></VCard
        >
        <VButton
          type="secondary"
          :loading="saving"
          :disabled="busy || !dirty || design.data.value.auditPending"
          @click="saveBatch"
          >保存批次</VButton
        >
      </form>
    </template>
    <VButton
      :disabled="busy"
      :route="{ name: 'QslStock', query: { callsignId: instance.callsignId } }"
      >返回库存管理</VButton
    >
  </div>
</template>
