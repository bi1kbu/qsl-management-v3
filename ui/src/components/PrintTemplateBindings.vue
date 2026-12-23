<script setup lang="ts">
import { Dialog, Toast, VAlert, VButton, VCard, VEmpty, VModal } from '@halo-dev/components'
import { computed, onScopeDispose, ref, shallowRef, watch } from 'vue'
import { useRoute } from 'vue-router'
import type { CallsignInstance, RequestFailure } from '../api'
import { cardTypeText } from '../card-presentation'
import { printBindingApi, type PrintBinding, type PrintBindingCatalog } from '../print-binding-api'
import {
  bindingRows,
  bindingStateText,
  canChooseTemplate,
  matchesTemplate,
  type BindingRow,
} from '../print-bindings'
import type { PrintFileSummary } from '../print-file-api'
import { printPaperText } from '../print-files'
import { writeFailure } from '../request-failure'
import { createSubmission } from '../submission'
import { useUnsavedForm } from '../use-unsaved-form'
import ImagePreview from './ImagePreview.vue'
import ListCardHeader from './ListCardHeader.vue'
import ListFilterToggle from './ListFilterToggle.vue'
import ListPagination from './ListPagination.vue'
import RequestState from './RequestState.vue'

const props = defineProps<{
  instance: CallsignInstance
  catalog?: PrintBindingCatalog
  templates?: PrintFileSummary[]
  loading: boolean
  failure?: RequestFailure
  locked: boolean
}>()
const emit = defineEmits<{ refresh: []; 'access-denied': [failure: RequestFailure] }>()
const api = printBindingApi(props.instance.callsignId)
const submission = createSubmission()
const canManage = computed(() => !props.instance.blocked && !!props.catalog?.canManage)
const busy = ref(false)
const error = ref('')
const stale = ref(false)
const locked = computed(() => busy.value || props.locked)
const route = useRoute()
const filter = ref(typeof route.query.cardDesignId === 'string' ? route.query.cardDesignId : '')
const needsReview = ref(false)
const page = ref(1)
const pageSize = 10
const rows = computed(() => {
  if (!props.catalog || !props.templates) return []
  return bindingRows(props.catalog, props.templates).filter(
    (row) =>
      (!filter.value || row.cardDesignId === filter.value) &&
      (!needsReview.value || (row.binding && row.binding.state !== 'READY')),
  )
})
const designs = computed(() => {
  const choices = new Map(
    props.catalog?.designs.map((design) => [design.cardDesignId, design.name]),
  )
  for (const binding of props.catalog?.items ?? []) {
    if (!choices.has(binding.cardDesignId)) choices.set(binding.cardDesignId, '卡款不可用')
  }
  if (filter.value && !choices.has(filter.value)) choices.set(filter.value, '卡款不可用')
  return choices
})
watch([filter, needsReview], () => (page.value = 1))
watch(rows, () => {
  if ((page.value - 1) * pageSize >= rows.value.length) page.value = 1
})

const current = shallowRef<BindingRow>()
const templateId = ref('')
const editable = computed(
  () => canManage.value && !!current.value && canChooseTemplate(current.value),
)
const choices = computed(() => {
  const row = current.value
  return row ? (props.templates?.filter((item) => matchesTemplate(row, item)) ?? []) : []
})
const selected = computed(() => choices.value.find((item) => item.id === templateId.value))
const unchanged = computed(
  () =>
    current.value?.binding?.state === 'READY' &&
    current.value.binding.templateId === templateId.value,
)
let disposed = false
onScopeDispose(() => (disposed = true))
useUnsavedForm(
  computed(
    () =>
      editable.value && !!selected.value && templateId.value !== current.value?.binding?.templateId,
  ),
  busy,
)

function open(row: BindingRow) {
  error.value = ''
  current.value = row
  templateId.value = row.template && matchesTemplate(row, row.template) ? row.template.id : ''
}

function refresh() {
  current.value = undefined
  error.value = ''
  emit('refresh')
}
watch(
  () => props.catalog,
  () => {
    stale.value = false
    error.value = ''
  },
)

async function write(
  row: BindingRow,
  operation: 'save' | 'remove' | 'retry',
  action: () => Promise<PrintBinding>,
) {
  if (disposed || !canManage.value || locked.value || stale.value) return
  busy.value = true
  error.value = ''
  try {
    const result = await action()
    if (disposed) return
    if (
      result?.callsignId !== props.instance.callsignId ||
      result.cardDesignId !== row.cardDesignId ||
      result.cardType !== row.cardType ||
      (row.binding && result.id !== row.binding.id) ||
      typeof result.auditPending !== 'boolean' ||
      typeof result.deleted !== 'boolean'
    ) {
      throw new Error('未能确认关联操作结果。')
    }
    submission.reset()
    if (result.auditPending || result.state === 'AUDIT_PENDING')
      Toast.warning('审计待补记，请核对关联、卡款和模板。')
    else if (operation === 'remove' && result.deleted) Toast.success('已解除模板关联。')
    else if (operation === 'retry') Toast.success('关联审计已补记。')
    else if (
      operation === 'save' &&
      result.state === 'READY' &&
      !result.deleted &&
      result.templateId === templateId.value &&
      result.designLayoutKey === row.design?.designLayoutKey
    )
      Toast.success('已确认模板关联。')
    else Toast.warning('关联状态已变化，请核对最新记录。')
    refresh()
  } catch (cause) {
    if (disposed) return
    const failure = writeFailure(cause)
    if (failure.forbidden) return emit('access-denied', failure)
    stale.value =
      failure.status === undefined ||
      failure.status === 404 ||
      failure.status === 409 ||
      failure.status >= 500
    error.value = failure.message
  } finally {
    busy.value = false
  }
}

function save() {
  const row = current.value
  const template = selected.value
  if (!editable.value || !row?.design || !template || unchanged.value) return
  const target = {
    templateId: template.id,
    templateVersion: template.version,
    designLayoutKey: row.design.designLayoutKey,
  }
  const binding = row.binding
  if (binding) return write(row, 'save', () => api.update(binding, target))
  const input = { ...target, cardDesignId: row.cardDesignId, cardType: row.cardType }
  return write(row, 'save', () => api.create(input, submission.forBody(input)))
}

function remove(row: BindingRow) {
  const binding = row.binding
  if (!binding || binding.deleted || binding.auditPending) return
  Dialog.warning({
    title: '解除套打模板关联？',
    description: `${row.design?.name || row.cardDesignId} · ${cardTypeText(row.cardType)} 将不再自动选用模板 ${binding.templateId}。共享模板和已有卡片保留。`,
    confirmText: '解除关联',
    confirmType: 'danger',
    showCancel: true,
    onConfirm: () => write(row, 'remove', () => api.remove(binding)),
  })
}

function retry(row: BindingRow) {
  const binding = row.binding
  if (binding?.auditPending) return write(row, 'retry', () => api.retry(binding))
}
</script>

<template>
  <VCard :body-class="['!qsl-p-0']">
    <template #header>
      <ListCardHeader title="卡款与套打模板">
        <ListFilterToggle v-model:active="needsReview" :disabled="locked"
          >仅看失效及待处理关联</ListFilterToggle
        >
        <VButton :disabled="locked" @click="refresh">刷新</VButton>
      </ListCardHeader>
    </template>
    <RequestState :loading="loading" :failure="failure" @retry="refresh" />
    <VAlert v-if="error && !current" type="error" :closable="false" :title="error" role="alert" />
    <template v-if="catalog && templates">
      <div class="qsl-list-filter-bar">
        <label class="qsl-min-w-0 qsl-max-w-full">
          <span class="qsl-filter-label">卡款</span>
          <select
            v-model="filter"
            :disabled="locked"
            class="qsl-h-9 qsl-max-w-full qsl-rounded qsl-border qsl-border-gray-300 qsl-bg-white qsl-px-3 qsl-text-sm"
          >
            <option value="">全部卡款</option>
            <option v-for="[id, name] in designs" :key="id" :value="id">
              {{ name }} · {{ id }}
            </option>
          </select>
        </label>
        <p v-if="!canManage" class="qsl-text-xs qsl-text-gray-500">
          当前仅可查看。管理关联需要未封锁实例的 P03 管理权限。
        </p>
      </div>
      <VEmpty
        v-if="!rows.length"
        :title="needsReview ? '没有需要处理的关联' : '没有可关联的卡款用途或已有记录'"
      />
      <ul v-else class="qsl-divide-y qsl-divide-gray-100">
        <li
          v-for="row in rows.slice((page - 1) * pageSize, page * pageSize)"
          :key="row.binding?.id || row.cardDesignId + ':' + row.cardType"
          class="qsl-list-row"
        >
          <div class="qsl-min-w-0 qsl-flex-1 qsl-space-y-1 qsl-break-words">
            <p>
              <strong
                >{{ row.design?.name || '卡款不可用' }} · {{ cardTypeText(row.cardType) }}</strong
              >
              <span v-if="row.design && row.cardType === 'QSL'">
                · 每卡 {{ row.design.qsoCapacity }} 条</span
              >
            </p>
            <p class="qsl-text-xs qsl-text-gray-500">卡款编号：{{ row.cardDesignId }}</p>
            <p v-if="row.binding" class="qsl-text-xs qsl-text-gray-600">
              {{ row.template?.name || '模板不可用' }} · {{ row.binding.templateId }}
              <span v-if="row.template"> · {{ printPaperText(row.template) }}</span>
            </p>
            <p
              class="qsl-text-xs"
              :class="
                row.binding && row.binding.state !== 'READY'
                  ? 'qsl-text-amber-700'
                  : 'qsl-text-gray-600'
              "
            >
              {{ row.binding?.deleted ? '已解除，' : ''
              }}{{ row.binding ? bindingStateText[row.binding.state] : '未关联' }}
              <span v-if="row.binding?.state === 'AUDIT_PENDING' && !row.binding.auditPending"
                >，请核对卡款或模板的待补审计</span
              >
              <span v-else-if="row.design?.auditPending && !row.binding">，请先补记卡款审计</span>
            </p>
          </div>
          <VButton v-if="row.design" size="sm" :disabled="locked" @click="open(row)">
            {{
              canManage && canChooseTemplate(row)
                ? row.binding
                  ? '更换或确认'
                  : '选择模板'
                : '查看打印面'
            }}
          </VButton>
          <VButton
            v-if="canManage && row.binding?.auditPending"
            size="sm"
            :disabled="locked || stale"
            @click="retry(row)"
            >补记审计</VButton
          >
          <VButton
            v-else-if="canManage && row.binding && !row.binding.deleted"
            type="danger"
            size="sm"
            :disabled="locked || stale"
            @click="remove(row)"
            >解除关联</VButton
          >
        </li>
      </ul>
      <ListPagination
        v-if="rows.length > pageSize"
        :page="page"
        :size="pageSize"
        :total="rows.length"
        :disabled="locked"
        @change="page = $event"
      />
    </template>
  </VCard>
  <VModal
    v-if="current?.design"
    :width="680"
    :mount-to-body="true"
    :layer-closable="false"
    :title="`${current.design.name} · ${cardTypeText(current.cardType)}`"
    @close="current = undefined"
  >
    <div class="qsl-space-y-3 qsl-text-sm">
      <VAlert v-if="error" type="error" :closable="false" :title="error" role="alert" />
      <p class="qsl-break-words">
        卡款编号：{{ current.cardDesignId }} · 设计版本：{{
          current.design.designVersion || '未填写'
        }}
      </p>
      <p>
        打印面（{{
          current.design.printSide === 'FRONT' ? '正面' : '反面'
        }}）仅供预览，不随文字打印。关联后忽略模板自带底图。
      </p>
      <ImagePreview
        :image="current.design.printImage"
        alt="卡款打印面"
        empty-text="打印面未设置图片，预览底图留空。"
      />
      <template v-if="editable">
        <p v-if="current.cardType === 'QSL'">
          此卡款每张可容纳 {{ current.design.qsoCapacity }} 条 QSO，只能选择容量相同的模板。
        </p>
        <p v-if="!choices.length">
          暂无适用的共享模板。请先上传符合此卡款用途的模板，或检查模板审计状态。
        </p>
        <FormKit
          v-else
          v-model="templateId"
          label="共享模板"
          type="select"
          :delay="0"
          :disabled="locked || stale"
          :options="[
            { label: '请选择模板', value: '' },
            ...choices.map((file) => ({
              label: file.name + ' · ' + printPaperText(file) + ' · ' + file.id,
              value: file.id,
            })),
          ]"
        />
        <p v-if="selected" class="qsl-break-words">
          模板编号：{{ selected.id }} · 记录版本 {{ selected.version }} · 进纸尺寸
          {{ printPaperText(selected) }}
        </p>
        <p class="qsl-text-xs qsl-text-gray-500">
          确认后，此呼号成员在线打印该用途的卡片时将使用所选模板。历史卡片仍需核对原版式。
        </p>
      </template>
    </div>
    <template #footer>
      <VButton v-if="stale" :disabled="locked" @click="refresh">刷新并重新核对</VButton>
      <VButton
        v-else-if="editable && choices.length"
        type="secondary"
        :loading="busy"
        :disabled="locked || !selected || unchanged"
        @click="save"
      >
        {{
          current.binding && current.binding.templateId === templateId
            ? '确认当前版式和模板'
            : '确认关联'
        }}
      </VButton>
      <VButton :disabled="busy" @click="current = undefined">{{
        editable ? '取消' : '关闭'
      }}</VButton>
    </template>
  </VModal>
</template>
