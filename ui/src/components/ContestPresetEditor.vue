<script setup lang="ts">
import { VAlert, VButton, VModal } from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import type { ContestPreset, ContestPresetField } from '../activity-api'
import { contestPresetApi } from '../activity-api'
import { isContestCoreField } from '../activity-form-defaults'
import {
  contestCoreRows,
  contestFieldChoices,
  contestFieldLimit,
  contestFieldTypes,
  copyContestPreset,
  parseContestPreset,
  replaceEditableContestFields,
} from '../contest-preset-form'
import { useScopedRequest } from '../use-scoped-request'
import RequestState from './RequestState.vue'

const preset = defineModel<ContestPreset>({ required: true })
const props = defineProps<{ disabled?: boolean }>()
const json = ref('')
const error = ref('')
const importNotice = ref('')
const file = ref<HTMLInputElement>()
let importRevision = 0

const catalog = useScopedRequest<Record<string, string>>()
const loadCatalog = () => catalog.run(() => contestPresetApi.fieldCatalog())
const catalogChoices = computed(() => contestFieldChoices(catalog.data.value ?? {}))
const editableFields = computed(() =>
  preset.value.fields.filter((field) => !isContestCoreField(field.adifKey)),
)
const coreFields = computed(() =>
  Object.entries(contestCoreRows).map(([key, row]) => ({
    ...row,
    key,
    stored: preset.value.fields.find(({ adifKey }) => adifKey === key),
  })),
)
const typeLabel = (field: ContestPresetField) =>
  contestFieldTypes.find(({ value }) => value === field.type)?.label ?? field.type

const draft = ref<ContestPresetField>()
const original = ref<ContestPresetField>()
const searching = ref(false)
const query = ref('')
const picked = ref('')
const draftError = ref('')
const blankField = (): ContestPresetField => ({
  name: '',
  adifKey: '',
  type: 'TEXT',
  required: false,
})
const usesCustom = computed(
  () =>
    picked.value === 'custom' ||
    (Boolean(picked.value) &&
      !catalogChoices.value.some(({ adifKey }) => adifKey === picked.value)),
)
const availableChoices = computed(() => {
  const inUse = new Set(
    editableFields.value.filter((field) => field !== original.value).map(({ adifKey }) => adifKey),
  )
  return catalogChoices.value.filter(({ adifKey }) => !inUse.has(adifKey))
})
const fieldOptions = computed(() => [
  { label: '请选择 ADIF 字段', value: '', attrs: { disabled: true } },
  ...availableChoices.value.map(({ adifKey, label }) => ({ label, value: adifKey })),
  { label: '自定义字段', value: 'custom' },
])
const searchResults = computed(() => {
  const keyword = query.value.trim().toLowerCase()
  return availableChoices.value.filter(({ label }) => label.toLowerCase().includes(keyword))
})

function openField(field?: ContestPresetField) {
  if (props.disabled || (!field && preset.value.fields.length >= contestFieldLimit)) return
  original.value = field
  draft.value = field
    ? { ...field, options: field.options?.slice() ?? field.options }
    : blankField()
  picked.value = field?.adifKey ?? ''
  draftError.value = ''
  if (!catalog.data.value && !catalog.loading.value) void loadCatalog()
}

function closeField() {
  searching.value = false
  draft.value = undefined
  original.value = undefined
}

watch(preset, closeField)

function openSearch() {
  if (!draft.value || props.disabled) return
  query.value = ''
  searching.value = true
}

function selectSearchResult(value: string) {
  selectField(value)
  searching.value = false
}

function selectField(value: unknown) {
  if (
    !draft.value ||
    props.disabled ||
    typeof value !== 'string' ||
    !value ||
    value === picked.value
  )
    return
  if (value === 'custom' && usesCustom.value) {
    picked.value = value
    return
  }
  const standard = catalogChoices.value.find(({ adifKey }) => adifKey === value)
  if (!standard && value !== 'custom') return
  const { required } = draft.value
  draft.value = standard
    ? { name: standard.name, adifKey: standard.adifKey, type: standard.type, required }
    : { ...blankField(), required }
  picked.value = value
  draftError.value = ''
}

function applyField() {
  if (props.disabled || !draft.value) return
  const field = {
    ...draft.value,
    name: draft.value.name.trim(),
    adifKey: draft.value.adifKey.trim().toUpperCase(),
  }
  if (!field.name || !/^[A-Z][A-Z0-9_]{0,63}$/.test(field.adifKey)) {
    draftError.value = '请填写字段名称，并使用以字母开头的 ADIF 变量名。'
    return
  }
  if (isContestCoreField(field.adifKey)) {
    draftError.value = '系统基础字段已在列表中。'
    return
  }
  if (
    editableFields.value.some((item) => item !== original.value && item.adifKey === field.adifKey)
  ) {
    draftError.value = '此 ADIF 变量名已在列表中。'
    return
  }
  if (original.value) {
    const index = preset.value.fields.indexOf(original.value)
    if (index < 0) return
    preset.value.fields.splice(index, 1, field)
  } else if (preset.value.fields.length < contestFieldLimit) {
    preset.value.fields.push(field)
  }
  closeField()
}

function removeField(field: ContestPresetField) {
  if (props.disabled || isContestCoreField(field.adifKey)) return
  const index = preset.value.fields.indexOf(field)
  if (index >= 0) preset.value.fields.splice(index, 1)
}

function changeType(field: ContestPresetField, value: unknown) {
  const type = contestFieldTypes.find((option) => option.value === value)?.value
  if (props.disabled || !type || type === field.type) return
  field.type = type
  field.options = null
  field.maxLength = null
  field.min = null
  field.max = null
}

function importJson(text: string) {
  if (props.disabled) return
  importRevision++
  error.value = ''
  importNotice.value = ''
  try {
    const imported = parseContestPreset(text)
    const next = replaceEditableContestFields(preset.value, imported)
    if (next.fields.length > contestFieldLimit) {
      error.value = '预设最多可保存 48 项配置字段，请减少导入字段。'
      return
    }
    preset.value = next
    json.value = text
    if (imported.fields.some(({ adifKey }) => isContestCoreField(adifKey))) {
      importNotice.value = '已载入可配置字段。系统基础字段保留当前设置。'
    }
  } catch (cause) {
    error.value =
      cause instanceof SyntaxError
        ? 'JSON 格式无效，请检查文本。'
        : cause instanceof Error
          ? cause.message
          : '预设版本或字段格式无效。'
  }
}

async function readFile(event: Event) {
  const element = event.target
  if (!(element instanceof HTMLInputElement)) return
  const chosen = element.files?.[0]
  element.value = ''
  if (!chosen || props.disabled) return
  const revision = ++importRevision
  if (chosen.size > 256 * 1024) {
    error.value = '预设文件不得大于 256 KiB。'
    return
  }
  try {
    const text = new TextDecoder('utf-8', { fatal: true }).decode(await chosen.arrayBuffer())
    if (!props.disabled && revision === importRevision) importJson(text)
  } catch {
    if (revision === importRevision)
      error.value = '无法读取预设文件，请使用 UTF-8 编码的 JSON 文件。'
  }
}

function exportJson() {
  json.value = JSON.stringify(copyContestPreset(preset.value), null, 2)
  error.value = ''
  importNotice.value = ''
}
</script>

<template>
  <div class="qsl-space-y-3">
    <div class="qsl-overflow-x-auto">
      <table
        class="qsl-data-table qsl-data-table-compact qsl-min-w-[580px]"
        aria-label="竞赛预设字段"
      >
        <thead>
          <tr>
            <th scope="col">字段名称</th>
            <th scope="col">ADIF 变量名</th>
            <th scope="col">输入类型</th>
            <th scope="col">填写要求</th>
            <th scope="col">默认值</th>
            <th scope="col">操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="{ key, name, type, stored } in coreFields" :key="key">
            <th scope="row">{{ name }}</th>
            <td>{{ key }}</td>
            <td>{{ type }}</td>
            <td>
              {{ (key === 'FREQ' || key === 'BAND') && !stored?.required ? '二选一' : '必填' }}
            </td>
            <td>{{ stored?.defaultValue || '—' }}</td>
            <td>系统固定</td>
          </tr>
          <tr v-for="field in editableFields" :key="field.adifKey">
            <th scope="row">{{ field.name }}</th>
            <td>{{ field.adifKey }}</td>
            <td>{{ typeLabel(field) }}</td>
            <td>{{ field.required ? '必填' : '选填' }}</td>
            <td class="qsl-max-w-[10rem] qsl-break-words">{{ field.defaultValue || '—' }}</td>
            <td>
              <div v-if="!disabled" class="qsl-flex qsl-gap-2">
                <VButton size="sm" :aria-label="`编辑 ${field.name}`" @click="openField(field)">
                  编辑
                </VButton>
                <VButton
                  size="sm"
                  type="danger"
                  :aria-label="`移除 ${field.name}`"
                  @click="removeField(field)"
                >
                  移除
                </VButton>
              </div>
              <span v-else>—</span>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
    <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
      <VButton
        :disabled="disabled || preset.fields.length >= contestFieldLimit"
        @click="openField()"
        >添加字段</VButton
      >
      <VButton :disabled="disabled" @click="file?.click()">选择 JSON 文件</VButton>
      <input ref="file" type="file" accept=".json,application/json" hidden @change="readFile" />
      <VButton @click="exportJson">导出 JSON</VButton>
    </div>
    <FormKit v-model="json" type="textarea" label="预设 JSON" :delay="0" />
    <VButton :disabled="disabled || !json.trim()" @click="importJson(json)">载入 JSON</VButton>
    <VAlert v-if="error" :closable="false" type="error" :title="error" />
    <p v-else-if="importNotice" role="status" class="qsl-text-sm qsl-text-gray-600">
      {{ importNotice }}
    </p>
    <VModal
      v-if="draft && !searching"
      :title="original ? '编辑竞赛字段' : '添加竞赛字段'"
      :width="620"
      :mount-to-body="true"
      :layer-closable="false"
      @close="closeField"
    >
      <RequestState
        :loading="catalog.loading.value"
        :failure="catalog.failure.value"
        @retry="loadCatalog"
      />
      <div class="qsl-flex qsl-flex-wrap qsl-items-end qsl-gap-2">
        <FormKit
          :model-value="usesCustom ? 'custom' : picked"
          type="select"
          label="ADIF 字段"
          :options="fieldOptions"
          :disabled="disabled"
          :delay="0"
          outer-class="qsl-min-w-0 qsl-flex-1 !qsl-py-0"
          @update:model-value="selectField"
        />
        <VButton :disabled="disabled || !catalog.data.value" @click="openSearch">
          搜索字段
        </VButton>
      </div>
      <fieldset v-if="picked" :disabled="disabled" class="qsl-grid qsl-gap-x-3 sm:qsl-grid-cols-2">
        <template v-if="usesCustom">
          <FormKit v-model="draft.name" type="text" label="字段名称" maxlength="60" :delay="0" />
          <FormKit
            v-model="draft.adifKey"
            type="text"
            label="ADIF 变量名"
            maxlength="64"
            :delay="0"
          />
        </template>
        <FormKit
          :model-value="draft.type"
          type="select"
          label="输入类型"
          :options="contestFieldTypes"
          :delay="0"
          @update:model-value="changeType(draft, $event)"
        />
        <FormKit
          v-model="draft.defaultValue"
          type="text"
          label="默认值"
          :help="draft.type === 'BOOLEAN' ? 'Y 表示是，N 表示否。' : undefined"
          :delay="0"
        />
        <FormKit
          v-if="draft.type === 'TEXT'"
          :model-value="draft.maxLength"
          type="number"
          min="1"
          max="500"
          step="1"
          label="最大长度"
          :delay="0"
          @update:model-value="
            draft.maxLength = $event == null || $event === '' ? null : Number($event)
          "
        />
        <template v-if="draft.type === 'INTEGER' || draft.type === 'NUMBER'">
          <FormKit v-model="draft.min" type="text" label="最小值" :delay="0" />
          <FormKit v-model="draft.max" type="text" label="最大值" :delay="0" />
        </template>
        <FormKit
          v-if="draft.type === 'CHOICE'"
          :model-value="draft.options?.join('\n') ?? ''"
          type="textarea"
          label="候选值（每行一项）"
          :delay="0"
          @update:model-value="draft.options = String($event ?? '').split(/\r?\n/)"
        />
        <FormKit v-model="draft.required" type="checkbox" label="必填" :delay="0" />
      </fieldset>
      <VAlert v-if="draftError" :closable="false" type="error" :title="draftError" />
      <template #footer>
        <VButton
          type="secondary"
          class="btn-success"
          :disabled="disabled || !picked"
          @click="applyField"
        >
          确定
        </VButton>
        <VButton @click="closeField">取消</VButton>
      </template>
    </VModal>
    <VModal
      v-if="draft && searching"
      title="搜索 ADIF 字段"
      :width="620"
      :mount-to-body="true"
      :layer-closable="false"
      @close="searching = false"
    >
      <FormKit
        v-model="query"
        type="search"
        label="字段名称或 ADIF 变量名"
        placeholder="输入关键词"
        autofocus
        :disabled="disabled"
        :delay="0"
      />
      <ul v-if="searchResults.length" class="qsl-max-h-64 qsl-space-y-1 qsl-overflow-y-auto">
        <li v-for="{ adifKey, label } in searchResults" :key="adifKey">
          <VButton
            size="sm"
            class="qsl-w-full !qsl-justify-start"
            :disabled="disabled"
            @click="selectSearchResult(adifKey)"
          >
            {{ label }}
          </VButton>
        </li>
      </ul>
      <p v-else role="status" class="qsl-text-sm qsl-text-gray-500">无匹配字段。</p>
      <template #footer>
        <VButton :disabled="disabled" @click="selectSearchResult('custom')">自定义字段</VButton>
        <VButton @click="searching = false">返回字段设置</VButton>
      </template>
    </VModal>
  </div>
</template>
