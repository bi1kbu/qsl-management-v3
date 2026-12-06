<script setup lang="ts">
import { VButton, VCard } from '@halo-dev/components'
import { computed, watch } from 'vue'
import { api, type RequestFailure } from '../api'
import { useScopedRequest } from '../use-scoped-request'
import ListCardHeader from './ListCardHeader.vue'

const drafts = defineModel<string[]>({ required: true })
const props = defineProps<{ callsignId: string; disabled: boolean }>()
const emit = defineEmits<{
  select: [index: number, call: string]
  clear: []
  'access-denied': [failure: RequestFailure]
}>()
const lookups = drafts.value.map(() => useScopedRequest<string[]>())
const hasDrafts = computed(() => drafts.value.some((draft) => draft.trim()))
const history = computed(() =>
  drafts.value.map((draft, index) => {
    const exact = draft.trim().toUpperCase()
    return lookups[index]?.data.value?.filter((call) => call.toUpperCase() !== exact) ?? []
  }),
)
const historyRows = computed(() => Math.max(0, ...history.value.map((calls) => calls.length)))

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

function select(index: number, call?: string) {
  if (!props.disabled && call?.trim()) emit('select', index, call)
}
</script>

<template>
  <VCard>
    <template #header>
      <ListCardHeader title="呼号堆叠">
        <VButton type="danger" size="sm" :disabled="disabled || !hasDrafts" @click="emit('clear')">
          清空
        </VButton>
      </ListCardHeader>
    </template>
    <fieldset :disabled="disabled" class="qsl-min-w-0">
      <div class="qsl-table-scroll">
        <table
          aria-label="呼号堆叠候选"
          class="qsl-data-table qsl-data-table-compact qsl-stack-table qsl-min-w-[64rem] qsl-table-fixed"
        >
          <thead>
            <tr>
              <th v-for="(draft, index) in drafts" :key="index" scope="col">
                <FormKit
                  v-model="drafts[index]"
                  type="text"
                  :label="`呼号 ${index + 1}`"
                  maxlength="64"
                  outer-class="!qsl-m-0"
                  :delay="0"
                  @keydown.enter.prevent="select(index, draft)"
                />
              </th>
            </tr>
          </thead>
          <tbody v-if="hasDrafts">
            <tr>
              <td v-for="(draft, index) in drafts" :key="index" class="qsl-stack-candidate">
                <button
                  v-if="draft.trim()"
                  type="button"
                  class="qsl-stack-choice"
                  :aria-label="`按原样填入 ${draft}`"
                  @click="select(index, draft)"
                >
                  {{ draft }}
                </button>
              </td>
            </tr>
            <tr v-for="row in historyRows" :key="row">
              <td v-for="(calls, index) in history" :key="index" class="qsl-stack-candidate">
                <button
                  v-if="calls[row - 1]"
                  type="button"
                  class="qsl-stack-choice"
                  :aria-label="`填入历史呼号 ${calls[row - 1]}`"
                  @click="select(index, calls[row - 1])"
                >
                  {{ calls[row - 1] }}
                </button>
              </td>
            </tr>
          </tbody>
          <tfoot v-if="lookups.some((lookup) => lookup.loading.value || lookup.failure.value)">
            <tr>
              <td v-for="(lookup, index) in lookups" :key="index">
                <p v-if="lookup.loading.value" role="status" class="qsl-text-xs qsl-text-gray-500">
                  正在查找历史呼号
                </p>
                <p v-if="lookup.failure.value" role="alert" class="qsl-text-xs qsl-text-red-600">
                  {{ lookup.failure.value.message }}
                </p>
              </td>
            </tr>
          </tfoot>
        </table>
      </div>
    </fieldset>
  </VCard>
</template>

<style scoped>
.qsl-stack-table :is(th, td) {
  @apply qsl-border qsl-border-gray-200;
}

.qsl-stack-table .qsl-stack-candidate {
  @apply qsl-p-0;
}

.qsl-stack-choice {
  @apply qsl-block qsl-min-h-8 qsl-w-full qsl-whitespace-pre-wrap qsl-break-all qsl-px-2 qsl-py-1 qsl-text-left hover:qsl-bg-gray-100 focus-visible:qsl-outline focus-visible:qsl-outline-2 focus-visible:-qsl-outline-offset-2 disabled:qsl-opacity-50;
}
</style>
