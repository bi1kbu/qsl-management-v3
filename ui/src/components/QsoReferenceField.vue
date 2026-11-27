<script setup lang="ts">
import { VButton } from '@halo-dev/components'
import { computed, inject, onScopeDispose, ref, useId, watch } from 'vue'
import { api, requestFailure, type ReferenceField, type ReferenceSuggestions } from '../api'
import { entryEquipmentSuggestions, equipmentCandidates } from '../entry-equipment-catalog'

const value = defineModel<string>({ required: true })
const props = defineProps<{
  label: string
  field: ReferenceField
  call: string
  subject: string
  disabled: boolean
  enabled: boolean
  modelsOnly?: boolean
  maxlength?: number
  required?: boolean
  help?: string
}>()
const items = ref<ReferenceSuggestions['items']>()
const brand = ref('')
const category = computed(() => {
  const field = props.field
  if (field === 'RIG' || field === 'ANTENNA' || field === 'FEEDLINE') return field
})
const searchesEquipment = computed(() => Boolean(category.value))
const equipment = inject(entryEquipmentSuggestions)
const automatic = computed(() => Boolean(equipment && category.value))
const modelInputId = useId()
const hasFocus = ref(false)
const dismissed = ref<{ model: string; brand: string }>()
const autoSearch = computed(
  () =>
    automatic.value &&
    props.enabled &&
    !props.disabled &&
    hasFocus.value &&
    (dismissed.value?.model !== value.value || dismissed.value?.brand !== brand.value) &&
    Boolean(brand.value.trim() || value.value.trim()),
)
const history = ref<ReferenceSuggestions['items']>([])
const historyLoading = ref(false)
const historyError = ref('')
const shownItems = computed(() => {
  if (!automatic.value) return items.value
  if (!autoSearch.value) return undefined
  const catalog = equipment?.catalog.value
  if (!catalog || !category.value) return items.value
  return equipmentCandidates(catalog, category.value, value.value, brand.value, history.value)
})
const loading = ref(false)
const error = ref('')
let revision = 0
function clear() {
  revision++
  items.value = undefined
  loading.value = false
  error.value = ''
}
watch(() => [value.value, brand.value, props.call, props.subject, props.enabled], clear)
onScopeDispose(clear)

function focusSuggestions() {
  if (!hasFocus.value) dismissed.value = undefined
  hasFocus.value = true
}

function blurSuggestions(event: FocusEvent) {
  if (!(event.currentTarget instanceof HTMLElement)) return
  if (
    !(event.relatedTarget instanceof Node) ||
    !event.currentTarget.contains(event.relatedTarget)
  ) {
    hasFocus.value = false
  }
}

function dismissSuggestions() {
  dismissed.value = { model: value.value, brand: brand.value }
}

function chooseSuggestion(choice: string) {
  value.value = choice
  if (!automatic.value) return
  dismissSuggestions()
  document.getElementById(modelInputId)?.focus()
}

function searchEquipmentOnEnter(event: KeyboardEvent) {
  if (!searchesEquipment.value || !props.enabled) return
  event.preventDefault()
  if (!automatic.value) void suggest()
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
      ...(searchesEquipment.value && brand.value.trim() ? { brand: brand.value.trim() } : {}),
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
    autoSearch.value && equipment?.catalog.value === null
      ? [value.value, brand.value, props.call, props.subject]
      : undefined,
  (query, _, onCleanup) => {
    if (!query) return
    const timer = setTimeout(suggest, 300)
    onCleanup(() => clearTimeout(timer))
  },
)
</script>

<template>
  <div @focusin="focusSuggestions" @focusout="blurSuggestions" @keydown.esc="dismissSuggestions">
    <div :class="{ 'qsl-grid qsl-gap-2 sm:qsl-grid-cols-2': enabled && searchesEquipment }">
      <FormKit
        v-if="enabled && searchesEquipment"
        v-model="brand"
        outer-class="!qsl-py-0"
        type="text"
        :label="`${label}品牌检索`"
        placeholder="可选"
        :maxlength="200"
        :disabled="disabled"
        :delay="0"
        @keydown.enter="searchEquipmentOnEnter"
      />
      <FormKit
        :id="modelInputId"
        v-model="value"
        outer-class="!qsl-py-0"
        type="text"
        :label="searchesEquipment && enabled ? `${label}型号` : label"
        :maxlength="maxlength || 500"
        :required="required"
        :help="help"
        :disabled="disabled"
        :delay="0"
        @keydown.enter="searchEquipmentOnEnter"
      />
    </div>
    <template v-if="enabled">
      <VButton
        v-if="!automatic"
        size="sm"
        :disabled="disabled || loading"
        :loading="loading"
        @click="suggest"
      >
        {{ modelsOnly ? '查找型号' : '查找曾用资料 / 型号' }}
      </VButton>
      <p
        v-if="error && (!automatic || autoSearch)"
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
          !shownItems?.length &&
          (equipment?.catalog.value === undefined || loading || historyLoading)
        "
        role="status"
        class="qsl-mt-2 qsl-text-xs qsl-text-gray-500"
      >
        正在查找型号…
      </p>
      <p
        v-else-if="shownItems?.length === 0"
        role="status"
        class="qsl-mt-2 qsl-text-xs qsl-text-gray-500"
      >
        {{
          searchesEquipment
            ? '没有匹配型号，可在型号栏填写完整设备名称。'
            : '没有匹配资料，可保留已知输入。'
        }}
      </p>
      <ul
        v-else-if="shownItems?.length"
        class="qsl-mt-2 qsl-max-h-60 qsl-space-y-2 qsl-overflow-y-auto"
        :aria-label="`${label}候选`"
      >
        <li v-for="item in shownItems" :key="item.id">
          <VButton size="sm" :disabled="disabled" @click="chooseSuggestion(item.value)">
            {{ item.label || item.value }} · {{ item.source === 'USED' ? '曾用' : '型号库' }}
          </VButton>
        </li>
      </ul>
    </template>
  </div>
</template>
