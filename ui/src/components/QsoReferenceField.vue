<script setup lang="ts">
import { VButton } from '@halo-dev/components'
import { onScopeDispose, ref, watch } from 'vue'
import { api, requestFailure, type ReferenceField, type ReferenceSuggestions } from '../api'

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
}>()
const items = ref<ReferenceSuggestions['items']>()
const loading = ref(false)
const error = ref('')
let revision = 0
function clear() {
  revision++
  items.value = undefined
  loading.value = false
  error.value = ''
}
watch(() => [value.value, props.call, props.subject, props.enabled], clear)
onScopeDispose(clear)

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
</script>

<template>
  <div>
    <FormKit
      v-model="value"
      outer-class="!qsl-py-0"
      type="text"
      :label="label"
      :maxlength="maxlength || 500"
      :disabled="disabled"
      :delay="0"
    />
    <template v-if="enabled">
      <VButton size="sm" :disabled="disabled || loading" :loading="loading" @click="suggest">
        {{ modelsOnly ? '查找型号' : '查找曾用资料 / 型号' }}
      </VButton>
      <p v-if="error" role="alert" class="qsl-mt-2 qsl-text-xs qsl-text-red-600">{{ error }}</p>
      <p
        v-else-if="items?.length === 0"
        role="status"
        class="qsl-mt-2 qsl-text-xs qsl-text-gray-500"
      >
        没有匹配资料，可保留已知输入。
      </p>
      <ul v-else-if="items" class="qsl-mt-2 qsl-space-y-2">
        <li v-for="item in items" :key="item.id">
          <VButton size="sm" :disabled="disabled" @click="value = item.value">
            {{ item.value }} · {{ item.source === 'USED' ? '曾用' : '型号库' }}
          </VButton>
        </li>
      </ul>
    </template>
  </div>
</template>
