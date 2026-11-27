<script setup lang="ts">
import { VCard } from '@halo-dev/components'
import { watch } from 'vue'
import { api, type RequestFailure } from '../api'
import { useScopedRequest } from '../use-scoped-request'

const drafts = defineModel<string[]>({ required: true })
const props = defineProps<{ callsignId: string; disabled: boolean }>()
const emit = defineEmits<{
  select: [index: number, call: string]
  'access-denied': [failure: RequestFailure]
}>()
const lookups = drafts.value.map(() => useScopedRequest<string[]>())

for (const [index, lookup] of lookups.entries()) {
  watch(
    [() => props.callsignId, () => drafts.value[index]?.trim()],
    ([callsignId, text], _, onCleanup) => {
      lookup.clear()
      if (!text) return
      const timer = setTimeout(() => {
        void lookup.run(() => api.callsignSuggestions(callsignId, text))
      }, 200)
      onCleanup(() => clearTimeout(timer))
    },
    { immediate: true },
  )
  watch(lookup.failure, (failure) => {
    if (failure?.forbidden) emit('access-denied', failure)
  })
}

function select(index: number, call: string) {
  if (!props.disabled && call.trim()) emit('select', index, call)
}
</script>

<template>
  <VCard title="呼号堆叠">
    <fieldset
      :disabled="disabled"
      class="qsl-grid qsl-grid-cols-1 qsl-gap-3 sm:qsl-grid-cols-2 lg:qsl-grid-cols-5"
    >
      <div v-for="(draft, index) in drafts" :key="index" class="qsl-min-w-0 qsl-space-y-2">
        <FormKit
          v-model="drafts[index]"
          type="text"
          :label="`呼号 ${index + 1}`"
          maxlength="64"
          :delay="0"
          @keydown.enter.prevent="select(index, draft)"
        />
        <ul v-if="draft.trim()" class="qsl-space-y-1 qsl-text-sm">
          <li>
            <button type="button" class="qsl-break-all qsl-underline" @click="select(index, draft)">
              使用原样输入 {{ draft }}
            </button>
          </li>
          <li
            v-for="call in lookups[index]?.data.value?.filter(
              (value) => value.toUpperCase() !== draft.trim().toUpperCase(),
            )"
            :key="call"
          >
            <button type="button" class="qsl-break-all qsl-underline" @click="select(index, call)">
              {{ call }}
            </button>
          </li>
        </ul>
        <p v-if="lookups[index]?.loading.value" role="status" class="qsl-text-xs qsl-text-gray-500">
          正在查找历史呼号
        </p>
        <p v-if="lookups[index]?.failure.value" role="alert" class="qsl-text-xs qsl-text-red-600">
          {{ lookups[index]?.failure.value?.message }}
        </p>
      </div>
    </fieldset>
  </VCard>
</template>
