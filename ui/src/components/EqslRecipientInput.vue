<script setup lang="ts">
import { VAlert, VButton } from '@halo-dev/components'
import { watch } from 'vue'
import type { RequestFailure } from '../api'
import { eqslQrzApi, type EqslEmailCandidates } from '../eqsl-qrz-api'
import { useScopedRequest } from '../use-scoped-request'
import RequestState from './RequestState.vue'
const props = defineProps<{
  callsignId: string
  callsign: string | null
  modelValue: string
  disabled?: boolean
}>()
const emit = defineEmits<{
  'update:modelValue': [value: string]
  'access-denied': [failure: RequestFailure]
}>()
const result = useScopedRequest<EqslEmailCandidates>()
watch([() => props.callsignId, () => props.callsign], result.clear, { flush: 'sync' })
watch(result.failure, (failure) => {
  if (failure?.forbidden) emit('access-denied', failure)
})
async function lookup() {
  if (props.disabled || !props.callsign || result.loading.value) return
  await result.run(() => eqslQrzApi.candidates(props.callsignId, props.callsign!))
}
</script>
<template>
  <div class="qsl-space-y-2">
    <div class="qsl-flex qsl-flex-wrap qsl-items-end qsl-gap-2">
      <FormKit
        :model-value="modelValue"
        type="email"
        label="收件邮箱"
        :disabled="disabled"
        @update:model-value="(value: unknown) => emit('update:modelValue', String(value || ''))"
      />
      <VButton :disabled="disabled || !callsign || result.loading.value" @click="lookup"
        >从 QRZ 查询候选</VButton
      >
    </div>
    <RequestState :loading="result.loading.value" :failure="result.failure.value" @retry="lookup" />
    <div v-if="result.data.value" class="qsl-space-y-2">
      <p class="qsl-text-xs qsl-text-gray-500">
        {{ result.data.value.callsign }} ·
        {{
          result.data.value.method === 'XML' ? '官方 XML' : '网页内容'
        }}，请根据原文自行选定收件邮箱。
      </p>
      <VAlert
        v-if="!result.data.value.candidates.candidates.length"
        :closable="false"
        type="info"
        title="该来源内容未列出邮箱"
        description="可人工核实并输入收件邮箱。"
      />
      <p
        v-for="(notice, index) in result.data.value.candidates.notices"
        :key="index"
        class="qsl-text-xs qsl-text-amber-700"
      >
        {{ notice }}
      </p>
      <div
        v-for="candidate in result.data.value.candidates.candidates"
        :key="candidate.address"
        class="qsl-space-y-1 qsl-border-t qsl-border-gray-100 qsl-py-2"
      >
        <VButton
          size="sm"
          :disabled="disabled"
          @click="emit('update:modelValue', candidate.address)"
          >{{ candidate.address }} · 选用此邮箱</VButton
        >
        <div
          v-for="(evidence, index) in candidate.evidence"
          :key="index"
          class="qsl-text-xs qsl-text-gray-600"
        >
          <p>
            {{
              evidence.section ||
              (evidence.location === 'XML_EMAIL_FIELD'
                ? 'XML 邮箱字段'
                : evidence.location === 'HTML_MAILTO'
                  ? '邮箱链接'
                  : '可见文字')
            }}
          </p>
          <p class="qsl-whitespace-pre-wrap qsl-break-words">{{ evidence.originalValue }}</p>
          <p class="qsl-whitespace-pre-wrap qsl-break-words">{{ evidence.context }}</p>
        </div>
      </div>
    </div>
  </div>
</template>
