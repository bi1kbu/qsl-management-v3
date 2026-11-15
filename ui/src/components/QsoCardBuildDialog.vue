<script setup lang="ts">
import { VAlert, VButton, VCard, VEmpty, VModal } from '@halo-dev/components'
import { computed, onUnmounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { requestFailure, type CallsignInstance, type RequestFailure } from '../api'
import { cardApi, type DesignInventory, type CardDesign, type Page } from '../card-api'
import { cardBuildApi, cardBuildSelection, type CardBuildScope } from '../card-build-api'
import { cardUsageLabel } from '../card-design-usages'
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
const designs = useScopedRequest<Page<CardDesign>>()
const stock = useScopedRequest<DesignInventory>()
const selectedDesign = ref<CardDesign>()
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
  () =>
    !busy.value &&
    !scopeError.value &&
    !!selectedDesign.value?.usages.qsl &&
    !!stock.data.value &&
    !stock.data.value.anomaly &&
    stock.data.value.creatable > 0,
)
const loadDesigns = () =>
  designs.run(() =>
    cardApi.designs(props.instance.callsignId, designPage.value, {
      selectable: true,
      usage: 'QSL',
    }),
  )
const loadStock = () => {
  const design = selectedDesign.value
  return design
    ? stock.run(() => cardApi.designInventory(props.instance.callsignId, design.cardDesignId))
    : stock.clear()
}
watch([() => props.instance.callsignId, designPage], loadDesigns, { immediate: true })
watch([designs.failure, stock.failure], (failures) => {
  for (const failure of failures) {
    if (failure?.forbidden) emit('access-denied', failure)
  }
})

function chooseDesign(design: CardDesign) {
  if (
    busy.value ||
    !design.usages.qsl ||
    selectedDesign.value?.cardDesignId === design.cardDesignId
  )
    return
  selectedDesign.value = design
  void loadStock()
}

async function createDraft() {
  if (!canCreate.value || !selectedDesign.value) return
  busy.value = true
  error.value = ''
  try {
    const input = {
      cardDesignId: selectedDesign.value.cardDesignId,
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
        description="先选择本实例的 QSL 卡款，再生成持久预览任务。预览列出逐卡分组及无法建卡的原因；确认后由后台执行。"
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
            message="请先在库存管理启用允许用于 QSL 的卡款。"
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
                :disabled="!design.usages.qsl"
                @change="chooseDesign(design)"
              />
              <span>
                {{ design.name }} · 每卡 {{ design.qsoCapacity }} 条 ·
                {{ cardUsageLabel(design.usages) }} · 当前版本 {{ design.version }}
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

      <VCard v-if="selectedDesign" title="卡款库存">
        <RequestState
          :loading="stock.loading.value"
          :failure="stock.failure.value"
          @retry="loadStock"
        />
        <p
          v-if="stock.data.value"
          class="qsl-text-sm"
          :class="{ 'qsl-text-red-600': stock.data.value.anomaly }"
        >
          总数 {{ stock.data.value.totalQuantity }} · 已占用 {{ stock.data.value.occupied }} ·
          申请预占 {{ stock.data.value.reserved }} · 可用 {{ stock.data.value.available }}
          <span v-if="stock.data.value.anomaly"> · 库存异常，暂停建卡</span>
        </p>
      </VCard>

      <p v-if="!selectedDesign" class="qsl-text-xs qsl-text-gray-500">
        请选择一个可用卡款；服务器会按双方完整呼号和卡面容量生成逐卡计划。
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
