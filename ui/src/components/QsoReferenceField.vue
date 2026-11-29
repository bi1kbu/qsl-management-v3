<script setup lang="ts">
import { VButton } from '@halo-dev/components'
import { computed, inject, nextTick, onScopeDispose, ref, useId, watch } from 'vue'
import { api, requestFailure, type ReferenceField, type ReferenceSuggestions } from '../api'
import {
  entryEquipmentSuggestions,
  equipmentCandidates,
  equipmentChoices,
} from '../entry-equipment-catalog'

const value = defineModel<string>({ required: true })
const props = defineProps<{
  label: string
  field: Exclude<ReferenceField, 'FEEDLINE'>
  call: string
  subject: string
  disabled: boolean
  enabled: boolean
  modelsOnly?: boolean
  maxlength?: number
  required?: boolean
  help?: string
  activityOptions?: readonly string[]
}>()
const items = ref<ReferenceSuggestions['items']>()
const category = computed(() => {
  const field = props.field
  if (field === 'RIG' || field === 'ANTENNA') return field
})
const searchesEquipment = computed(() => Boolean(category.value))
const equipment = inject(entryEquipmentSuggestions)
const modelInputId = useId()
const candidatesId = `${modelInputId}-candidates`
const hasFocus = ref(false)
const initialValue = ref('')
const dismissed = ref<string>()
const activeId = ref<string>()
const equipmentOpen = computed(
  () =>
    searchesEquipment.value &&
    props.enabled &&
    !props.disabled &&
    hasFocus.value &&
    dismissed.value !== value.value,
)
const autoSearch = computed(() => equipmentOpen.value && Boolean(value.value.trim()))
const history = ref<ReferenceSuggestions['items']>([])
const historyLoading = ref(false)
const historyError = ref('')
const equipmentMatches = computed(() => {
  if (!equipmentOpen.value) return []
  const catalog = equipment?.catalog.value
  const matches = !autoSearch.value
    ? []
    : catalog && category.value
      ? equipmentCandidates(catalog, category.value, value.value, history.value)
      : (items.value ?? [])
  const activityQuery = value.value === initialValue.value ? '' : value.value
  return equipmentChoices(props.activityOptions ?? [], activityQuery, matches)
})
const expanded = computed(() => equipmentMatches.value.length > 0)
const activeIndex = computed(() =>
  equipmentMatches.value.findIndex(({ id }) => id === activeId.value),
)
function optionId(index: number) {
  return `${candidatesId}-${index}`
}
const loading = ref(false)
const error = ref('')
let revision = 0
function clear() {
  revision++
  items.value = undefined
  activeId.value = undefined
  loading.value = false
  error.value = ''
}
watch(
  [value, () => props.call, () => props.subject, () => props.enabled, () => props.disabled],
  clear,
)
onScopeDispose(clear)

function focusSuggestions() {
  if (!hasFocus.value) {
    dismissed.value = undefined
    initialValue.value = value.value
  }
  hasFocus.value = true
}

function blurSuggestions(event: FocusEvent) {
  if (!(event.currentTarget instanceof HTMLElement)) return
  if (
    !(event.relatedTarget instanceof Node) ||
    !event.currentTarget.contains(event.relatedTarget)
  ) {
    hasFocus.value = false
    activeId.value = undefined
  }
}

function dismissSuggestions(text = value.value) {
  dismissed.value = text
  activeId.value = undefined
}

function chooseSuggestion(choice: string) {
  value.value = choice
  if (searchesEquipment.value) {
    initialValue.value = choice
    dismissSuggestions(choice)
  }
}

function onInputKey(event: KeyboardEvent) {
  if (!searchesEquipment.value || !props.enabled || props.disabled || event.isComposing) return
  if (event.key === 'Escape' && (expanded.value || autoSearch.value)) {
    event.preventDefault()
    event.stopPropagation()
    dismissSuggestions()
  }
  if (event.key === 'Enter') {
    event.preventDefault()
    const selected = equipmentMatches.value[activeIndex.value]
    if (selected) chooseSuggestion(selected.value)
    else dismissSuggestions()
  }
  if (event.key !== 'ArrowDown' && event.key !== 'ArrowUp') return
  dismissed.value = undefined
  const choices = equipmentMatches.value
  if (!choices.length) return
  event.preventDefault()
  const last = choices.length - 1
  const current = activeIndex.value
  const next =
    event.key === 'ArrowDown'
      ? current >= last
        ? 0
        : current + 1
      : current <= 0
        ? last
        : current - 1
  activeId.value = choices[next]?.id
  void nextTick(() => document.getElementById(optionId(next))?.scrollIntoView({ block: 'nearest' }))
}

async function suggest() {
  if (!props.enabled || props.disabled || loading.value) return
  clear()
  const current = revision
  loading.value = true
  try {
    const result = await api.referenceSuggestions({
      call: props.call,
      subject: props.subject,
      field: props.field,
      query: value.value,
      ...(props.modelsOnly ? { scope: 'models' as const } : {}),
    })
    if (current === revision) items.value = result.items
  } catch (cause) {
    if (current === revision) error.value = requestFailure(cause).message
  } finally {
    if (current === revision) loading.value = false
  }
}

watch(
  () => {
    const field = category.value
    const call = props.call.trim()
    return equipment?.catalog.value &&
      props.enabled &&
      !props.modelsOnly &&
      hasFocus.value &&
      !props.disabled &&
      field &&
      call
      ? { field, call, subject: props.subject.trim() }
      : undefined
  },
  (contact, _, onCleanup) => {
    history.value = []
    historyError.value = ''
    historyLoading.value = false
    if (!contact || !equipment) return
    let current = true
    onCleanup(() => (current = false))
    historyLoading.value = true
    void equipment
      .usedModels(contact.field, contact.call, contact.subject)
      .then((used) => {
        if (current) history.value = used
      })
      .catch((cause: unknown) => {
        if (current) historyError.value = requestFailure(cause).message
      })
      .finally(() => {
        if (current) historyLoading.value = false
      })
  },
)

watch(
  () =>
    autoSearch.value && (!equipment || equipment.catalog.value === null)
      ? [value.value, props.call, props.subject]
      : undefined,
  (query, _, onCleanup) => {
    if (!query) return
    const timer = setTimeout(suggest, 300)
    onCleanup(() => clearTimeout(timer))
  },
)
</script>

<template>
  <div @focusin="focusSuggestions" @focusout="blurSuggestions">
    <div class="qsl-relative">
      <FormKit
        :id="modelInputId"
        v-model="value"
        outer-class="!qsl-py-0"
        type="text"
        :label="label"
        :placeholder="enabled && searchesEquipment ? '输入品牌、型号或别名' : undefined"
        :autocomplete="enabled && searchesEquipment ? 'off' : undefined"
        :role="enabled && searchesEquipment ? 'combobox' : undefined"
        :aria-autocomplete="enabled && searchesEquipment ? 'list' : undefined"
        :aria-expanded="enabled && searchesEquipment ? expanded : undefined"
        :aria-controls="expanded ? candidatesId : undefined"
        :aria-activedescendant="activeIndex >= 0 ? optionId(activeIndex) : undefined"
        :maxlength="maxlength || 500"
        :required="required"
        :help="help"
        :disabled="disabled"
        :delay="0"
        @keydown="onInputKey"
      />
      <ul
        v-if="expanded"
        :id="candidatesId"
        role="listbox"
        :aria-label="`${label}候选`"
        class="qsl-absolute qsl-inset-x-0 qsl-top-full qsl-z-20 qsl-max-h-60 qsl-overflow-y-auto qsl-rounded-md qsl-border qsl-border-gray-200 qsl-bg-white qsl-py-1 qsl-shadow-md"
      >
        <li
          v-for="(item, index) in equipmentMatches"
          :id="optionId(index)"
          :key="item.id"
          role="option"
          :aria-selected="index === activeIndex"
          :class="{ 'qsl-bg-gray-100': index === activeIndex }"
          class="qsl-flex qsl-cursor-pointer qsl-items-baseline qsl-gap-2 qsl-break-words qsl-px-3 qsl-py-2 qsl-text-sm hover:qsl-bg-gray-100"
          @mousedown.prevent
          @click="chooseSuggestion(item.value)"
        >
          <span class="qsl-min-w-0 qsl-flex-1">{{ item.label || item.value }}</span>
          <span class="qsl-shrink-0 qsl-text-xs qsl-text-gray-500">
            {{ item.source === 'ACTIVITY' ? '活动' : item.source === 'USED' ? '曾用' : '型号库' }}
          </span>
        </li>
      </ul>
    </div>
    <template v-if="enabled">
      <VButton
        v-if="!searchesEquipment"
        size="sm"
        :disabled="disabled || loading"
        :loading="loading"
        @click="suggest"
      >
        {{ modelsOnly ? '查找型号' : '查找曾用资料 / 型号' }}
      </VButton>
      <p
        v-if="error && (!searchesEquipment || autoSearch)"
        role="alert"
        class="qsl-mt-2 qsl-text-xs qsl-text-red-600"
      >
        {{ error }}
      </p>
      <p
        v-if="autoSearch && historyError"
        role="alert"
        class="qsl-mt-2 qsl-text-xs qsl-text-red-600"
      >
        曾用型号读取失败。{{ historyError }}
      </p>
      <p
        v-if="
          autoSearch &&
          !expanded &&
          ((equipment && equipment.catalog.value === undefined) || loading || historyLoading)
        "
        role="status"
        class="qsl-mt-2 qsl-text-xs qsl-text-gray-500"
      >
        正在查找型号…
      </p>
      <p
        v-else-if="
          (!searchesEquipment && items?.length === 0) ||
          (autoSearch && !expanded && (equipment?.catalog.value || items) && !historyError)
        "
        role="status"
        class="qsl-mt-2 qsl-text-xs qsl-text-gray-500"
      >
        {{
          searchesEquipment ? '没有匹配型号，可保留手填内容。' : '没有匹配资料，可保留已知输入。'
        }}
      </p>
      <ul
        v-else-if="!searchesEquipment && items?.length"
        class="qsl-mt-2 qsl-max-h-60 qsl-space-y-2 qsl-overflow-y-auto"
        :aria-label="`${label}候选`"
      >
        <li v-for="item in items" :key="item.id">
          <VButton size="sm" :disabled="disabled" @click="chooseSuggestion(item.value)">
            {{ item.label || item.value }} · {{ item.source === 'USED' ? '曾用' : '型号库' }}
          </VButton>
        </li>
      </ul>
    </template>
  </div>
</template>
