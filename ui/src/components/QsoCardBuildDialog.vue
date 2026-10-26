<script setup lang="ts">
import { VAlert, VButton, VCard, VEmpty, VModal } from '@halo-dev/components'
import { computed, onUnmounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { requestFailure, type CallsignInstance, type RequestFailure } from '../api'
import { cardApi, type CardBatch, type CardDesign, type Page } from '../card-api'
import { cardBuildApi, cardBuildSelection, type CardBuildScope } from '../card-build-api'
import ListPagination from './ListPagination.vue'
import RequestState from './RequestState.vue'
import type { QsoFilters } from '../qso-query'
import { createSubmission } from '../submission'
import { useScopedRequest } from '../use-scoped-request'

const props = defineProps<{
  instance: CallsignInstance
  filters: QsoFilters
  selectedIds: string[]
  total: number
}>()
const emit = defineEmits<{ close: []; 'access-denied': [failure: RequestFailure] }>()
const router = useRouter()
const scope = ref<CardBuildScope>(props.selectedIds.length ? 'SELECTED' : 'FILTERED')
const designPage = ref(1)
const batchPage = ref(1)
const designs = useScopedRequest<Page<CardDesign>>()
const batches = useScopedRequest<Page<CardBatch>>()
const selectedDesign = ref<CardDesign>()
const selectedBatch = ref<CardBatch>()
const busy = ref(false)
const error = ref('')
const submission = createSubmission()
let active = true
onUnmounted(() => {
  active = false
})

const count = computed(() => (scope.value === 'SELECTED' ? props.selectedIds.length : props.total))
const scopeError = computed(() => {
  if (props.filters.deleted) return '已删除通联不能用于批量建卡。'
  if (scope.value === 'SELECTED' && !props.selectedIds.length) return '请先勾选通联。'
  if (!count.value) return '当前范围没有通联。'
  if (count.value > 5000) return '最多选择 5000 条通联；请收窄筛选范围，不会只取前 5000 条。'
  return ''
})
const canCreate = computed(
  () => !busy.value && !scopeError.value && !!selectedDesign.value && !!selectedBatch.value,
)
const loadDesigns = () =>
  designs.run(() =>
    cardApi.designs(props.instance.callsignId, designPage.value, { selectable: true }),
  )
const loadBatches = () => {
  const design = selectedDesign.value
  return design
    ? batches.run(() =>
        cardApi.batches(props.instance.callsignId, design.cardDesignId, batchPage.value, {
          selectable: true,
        }),
      )
    : batches.clear()
}
watch([() => props.instance.callsignId, designPage], loadDesigns, { immediate: true })
watch(batchPage, loadBatches)
watch([designs.failure, batches.failure], (failures) => {
  for (const failure of failures) {
    if (failure?.forbidden) emit('access-denied', failure)
  }
})

function chooseDesign(design: CardDesign) {
  if (busy.value || selectedDesign.value?.cardDesignId === design.cardDesignId) return
  selectedDesign.value = design
  selectedBatch.value = undefined
  batchPage.value = 1
  batches.clear()
  void loadBatches()
}

async function createDraft() {
  if (!canCreate.value || !selectedBatch.value) return
  busy.value = true
  error.value = ''
  try {
    const input = {
      batchId: selectedBatch.value.batchId,
      ...cardBuildSelection(scope.value, props.selectedIds, props.filters),
    }
    const task = await cardBuildApi.create(props.instance.callsignId, {
      ...input,
      requestId: submission.forBody(input),
    })
    if (!active) return
    await router.push({
      name: 'QslCardBuildDetail',
      params: { taskId: task.id },
      query: { callsignId: props.instance.callsignId },
    })
    emit('close')
  } catch (cause) {
    if (!active) return
    const failure = requestFailure(cause)
    error.value = failure.message
    if (failure.forbidden) emit('access-denied', failure)
  } finally {
    if (active) busy.value = false
  }
}
</script>

<template>
  <VModal
    title="批量建卡预览"
    :width="900"
    :mount-to-body="true"
    :layer-closable="false"
    @close="!busy && emit('close')"
  >
    <div class="qsl-space-y-4 qsl-text-sm">
      <VAlert
        :closable="false"
        type="info"
        description="先选择本实例的 QSL 卡款和印刷批次，再生成持久预览任务。预览列出逐卡分组及无法建卡的原因；确认后由后台执行。"
      />
      <FormKit
        v-model="scope"
        type="select"
        label="建卡范围"
        :options="[
          { label: `手选通联（${selectedIds.length} 条）`, value: 'SELECTED' },
          { label: `当前全部筛选结果（${total} 条，不限当前页）`, value: 'FILTERED' },
        ]"
        :disabled="busy"
      />
      <VAlert v-if="scopeError" :closable="false" type="error" :description="scopeError" />
      <VAlert v-if="error" :closable="false" type="error" :description="error" role="alert" />

      <VCard title="选择可用 QSL 卡款">
        <RequestState
          :loading="designs.loading.value"
          :failure="designs.failure.value"
          @retry="loadDesigns"
        />
        <template v-if="designs.data.value">
          <VEmpty
            v-if="!designs.data.value.items.length"
            title="没有可用卡款"
            message="请先在库存管理启用用途为 QSL 或兼用的卡款。"
          />
          <fieldset v-else :disabled="busy" class="qsl-space-y-3">
            <label
              v-for="design in designs.data.value.items"
              :key="design.cardDesignId"
              class="qsl-flex qsl-items-start qsl-gap-3 qsl-text-sm qsl-text-gray-700"
            >
              <input
                type="radio"
                name="qsl-card-build-design"
                :checked="selectedDesign?.cardDesignId === design.cardDesignId"
                @change="chooseDesign(design)"
              />
              <span>
                {{ design.name }} · 每卡 {{ design.qsoCapacity }} 条 ·
                {{ design.purpose === 'BOTH' ? '兼用' : 'QSL' }} · 当前版本 {{ design.version }}
              </span>
            </label>
          </fieldset>
        </template>
        <template v-if="designs.data.value" #footer>
          <ListPagination
            :page="designPage"
            :size="designs.data.value.size"
            :total="designs.data.value.total"
            :disabled="busy"
            @change="designPage = $event"
          />
        </template>
      </VCard>

      <VCard v-if="selectedDesign" :title="`${selectedDesign.name} · 选择印刷批次`">
        <RequestState
          :loading="batches.loading.value"
          :failure="batches.failure.value"
          @retry="loadBatches"
        />
        <template v-if="batches.data.value">
          <VEmpty
            v-if="!batches.data.value.items.length"
            title="没有可用批次"
            message="请在库存管理为所选卡款登记可用印刷批次。"
          />
          <fieldset v-else :disabled="busy" class="qsl-space-y-3">
            <label
              v-for="batch in batches.data.value.items"
              :key="batch.batchId"
              class="qsl-flex qsl-items-start qsl-gap-3 qsl-text-sm qsl-text-gray-700"
            >
              <input
                type="radio"
                name="qsl-card-build-batch"
                :checked="selectedBatch?.batchId === batch.batchId"
                @change="selectedBatch = batch"
              />
              <span>{{ batch.name }} · 可用 {{ batch.available }} · 版本 {{ batch.version }}</span>
            </label>
          </fieldset>
        </template>
        <template v-if="batches.data.value" #footer>
          <ListPagination
            :page="batchPage"
            :size="batches.data.value.size"
            :total="batches.data.value.total"
            :disabled="busy"
            @change="batchPage = $event"
          />
        </template>
      </VCard>

      <p v-if="!selectedBatch" class="qsl-text-xs qsl-text-gray-500">
        请选择一个可用卡款和批次；服务器会按双方完整呼号和卡面容量生成逐卡计划。
      </p>
      <div class="qsl-flex qsl-justify-end qsl-gap-2">
        <VButton :disabled="busy" @click="emit('close')">取消</VButton>
        <VButton type="secondary" :loading="busy" :disabled="!canCreate" @click="createDraft">
          生成批量建卡预览
        </VButton>
      </div>
    </div>
  </VModal>
</template>
