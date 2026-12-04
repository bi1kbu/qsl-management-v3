<script setup lang="ts">
import { computed, inject, nextTick, ref, useId, watch } from 'vue'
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
const inputId = useId()
const candidatesId = `${inputId}-candidates`
const hasFocus = ref(false)
const initialValue = ref('')
const dismissed = ref<string>()
const activeId = ref<string>()
const suggestionsOpen = computed(
  () => props.enabled && !props.disabled && hasFocus.value && dismissed.value !== value.value,
)
const autoSearch = computed(
  () =>
    suggestionsOpen.value && Boolean((searchesEquipment.value ? value.value : props.call).trim()),
)
const catalog = computed(() => (searchesEquipment.value ? equipment?.catalog.value : undefined))
const catalogLoading = computed(
  () => searchesEquipment.value && Boolean(equipment) && catalog.value === undefined,
)
const history = ref<ReferenceSuggestions['items']>([])
const historyLoading = ref(false)
const historyError = ref('')
const suggestions = computed(() => {
  if (!suggestionsOpen.value) return []
  if (!searchesEquipment.value) return autoSearch.value ? (items.value ?? []) : []
  const matches = !autoSearch.value
    ? []
    : catalog.value && category.value
      ? equipmentCandidates(catalog.value, category.value, value.value, history.value)
      : (items.value ?? [])
  const activityQuery = value.value === initialValue.value ? '' : value.value
  return equipmentChoices(props.activityOptions ?? [], activityQuery, matches)
})
const expanded = computed(() => suggestions.value.length > 0)
const activeIndex = computed(() => suggestions.value.findIndex(({ id }) => id === activeId.value))
function optionId(index: number) {
  return `${candidatesId}-${index}`
}
const loading = ref(false)
const error = ref('')
watch([value, () => props.call, () => props.subject, () => props.field], () => {
  activeId.value = undefined
})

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
  initialValue.value = choice
  dismissSuggestions(choice)
}

function onInputKey(event: KeyboardEvent) {
  if (!props.enabled || props.disabled || event.isComposing) return
  if (event.key === 'Escape' && (expanded.value || autoSearch.value)) {
    event.preventDefault()
    event.stopPropagation()
    dismissSuggestions()
  }
  if (event.key === 'Enter' && (searchesEquipment.value || expanded.value)) {
    event.preventDefault()
    const selected = suggestions.value[activeIndex.value]
    if (selected) chooseSuggestion(selected.value)
    else dismissSuggestions()
  }
  if (event.key !== 'ArrowDown' && event.key !== 'ArrowUp') return
  dismissed.value = undefined
  const choices = suggestions.value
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

watch(
  () => {
    const field = category.value
    const call = props.call.trim()
    return catalog.value &&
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
  () => {
    if (!autoSearch.value || catalog.value || catalogLoading.value) return
    return {
      call: props.call,
      subject: props.subject,
      field: props.field,
      query: value.value,
      ...(props.modelsOnly ? { scope: 'models' as const } : {}),
    }
  },
  (query, _, onCleanup) => {
    items.value = undefined
    loading.value = Boolean(query)
    error.value = ''
    if (!query) return
    let current = true
    const timer = setTimeout(async () => {
      try {
        const result = await api.referenceSuggestions(query)
        if (current) items.value = result.items
      } catch (cause) {
        if (current) error.value = requestFailure(cause).message
      } finally {
        if (current) loading.value = false
      }
    }, 300)
    onCleanup(() => {
      current = false
      clearTimeout(timer)
    })
  },
)
</script>

<template>
  <div @focusin="focusSuggestions" @focusout="blurSuggestions">
    <div class="qsl-relative">
      <FormKit
        :id="inputId"
        v-model="value"
        outer-class="!qsl-py-0"
        type="text"
        :label="label"
        :placeholder="enabled && searchesEquipment ? '输入品牌、型号或别名' : undefined"
        :autocomplete="enabled ? 'off' : undefined"
        :role="enabled ? 'combobox' : undefined"
        :aria-autocomplete="enabled ? 'list' : undefined"
        :aria-expanded="enabled ? expanded : undefined"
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
          v-for="(item, index) in suggestions"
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
      <p v-if="autoSearch && error" role="alert" class="qsl-mt-2 qsl-text-xs qsl-text-red-600">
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
        v-if="autoSearch && !expanded && (catalogLoading || loading || historyLoading)"
        role="status"
        class="qsl-mt-2 qsl-text-xs qsl-text-gray-500"
      >
        {{ searchesEquipment ? '正在查找型号…' : '正在查找曾用资料…' }}
      </p>
      <p
        v-else-if="autoSearch && !expanded && (catalog || items) && !historyError"
        role="status"
        class="qsl-mt-2 qsl-text-xs qsl-text-gray-500"
      >
        {{
          searchesEquipment ? '没有匹配型号，可保留手填内容。' : '没有匹配资料，可保留已知输入。'
        }}
      </p>
    </template>
  </div>
</template>
