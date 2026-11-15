<script setup lang="ts">
import { VButton, VCard } from '@halo-dev/components'
import { computed, watch } from 'vue'
import type { RequestFailure } from '../api'
import { importApi, type QsoSources } from '../import-api'
import { useScopedRequest } from '../use-scoped-request'
import { useListExpansion } from '../use-list-expansion'
import ListDisclosure from './ListDisclosure.vue'
import RequestState from './RequestState.vue'

const props = defineProps<{ callsignId: string; qsoId: string }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const request = useScopedRequest<QsoSources>()
const data = computed(() => request.data.value)
const { expandedId, toggle } = useListExpansion(data)
const loading = computed(() => request.loading.value)
const failure = computed(() => request.failure.value)
const load = () => request.run(() => importApi.sources(props.callsignId, props.qsoId))
watch(
  () => [props.callsignId, props.qsoId] as const,
  () => void load(),
  { immediate: true },
)
watch(request.failure, (value) => {
  if (value?.forbidden) emit('access-denied', value)
})
function attributes(value: { attributes: Record<string, string> }) {
  return Object.entries(value.attributes)
    .map(([key, content]) => `${key}=${content}`)
    .join('、')
}
</script>

<template>
  <VCard title="导入来源与有效扩展字段">
    <RequestState :loading="loading" :failure="failure" @retry="load" />
    <template v-if="data">
      <p class="qsl-mb-3 qsl-text-xs qsl-text-gray-500">
        原始导入字段和定义仅供追溯；下方有效扩展字段反映当前记录采用的值及定义。人工编辑的通联事实不等于原始导入内容。
      </p>
      <p v-if="!data.origins.length" class="qsl-text-sm qsl-text-gray-500">
        这条通联没有导入来源。
      </p>
      <ListDisclosure
        v-for="(origin, index) in data.origins"
        :key="`${origin.batchId}-${origin.recordNumber}-${index}`"
        class="qsl-mb-3"
        :open="expandedId === `origin-${index}`"
        :label="`来源 ${index + 1}：${origin.filename} · 第 ${origin.recordNumber} 条`"
        @toggle="toggle(`origin-${index}`)"
      >
        <p class="qsl-mt-2 qsl-break-all qsl-text-xs">文件 SHA-256：{{ origin.fileSha256 }}</p>
        <p v-if="origin.sourceSoftware" class="qsl-mt-1 qsl-text-xs">
          来源软件：{{ origin.sourceSoftware }}
        </p>
        <VButton
          class="qsl-mt-2"
          size="sm"
          type="secondary"
          :route="{
            name: 'QslQsoImportDetail',
            params: { batchId: origin.batchId },
            query: { callsignId },
          }"
          >查看原导入批次</VButton
        >
        <details class="qsl-mt-2">
          <summary class="qsl-cursor-pointer qsl-text-xs">
            原始字段（{{ origin.fields.length }}）
          </summary>
          <dl class="qsl-mt-2 qsl-grid qsl-grid-cols-1 qsl-gap-2 sm:qsl-grid-cols-2">
            <div
              v-for="(field, fieldIndex) in origin.fields"
              :key="fieldIndex"
              class="qsl-break-words qsl-text-xs"
            >
              <dt class="qsl-font-medium">
                {{ field.name }}{{ field.type ? ` · ${field.type}` : '' }}
              </dt>
              <dd>{{ field.value }}</dd>
              <dd v-if="Object.keys(field.attributes).length" class="qsl-text-gray-500">
                {{ attributes(field) }}
              </dd>
            </div>
          </dl>
        </details>
        <details v-if="origin.definitions.length" class="qsl-mt-2">
          <summary class="qsl-cursor-pointer qsl-text-xs">
            原始 USERDEF 定义（{{ origin.definitions.length }}）
          </summary>
          <div
            v-for="(definition, definitionIndex) in origin.definitions"
            :key="definitionIndex"
            class="qsl-mt-2 qsl-text-xs"
          >
            <strong>{{ definition.name }}</strong> · 原编号 {{ definition.fieldId }} ·
            {{ definition.type }} · 枚举 {{ definition.enumeration ?? '无' }} · 范围
            {{ definition.range ?? '无' }}
            <p v-if="Object.keys(definition.attributes).length">{{ attributes(definition) }}</p>
            <p>原声明：{{ definition.sourceField.value }}</p>
          </div>
        </details>
      </ListDisclosure>
      <div v-if="data.identities.length" class="qsl-mt-4 qsl-border-t qsl-pt-3">
        <p class="qsl-text-sm qsl-font-medium">稳定来源记录 ID</p>
        <p v-for="(identity, index) in data.identities" :key="index" class="qsl-mt-1 qsl-text-xs">
          {{ identity.library }} · {{ identity.field }} = {{ identity.recordId }}
        </p>
      </div>
      <div class="qsl-mt-4 qsl-border-t qsl-pt-3">
        <p class="qsl-text-sm qsl-font-medium">当前有效扩展字段</p>
        <p v-if="!data.retainedValues.length" class="qsl-mt-1 qsl-text-xs qsl-text-gray-500">
          没有有效扩展字段。
        </p>
        <div
          v-for="(value, index) in data.retainedValues"
          :key="index"
          class="qsl-mt-2 qsl-break-words qsl-text-xs"
        >
          <strong>{{ value.field.name }}</strong
          >：{{ value.field.value }} · 类型
          {{ value.effectiveType ?? value.field.type ?? '未指定' }}
          <p v-if="Object.keys(value.field.attributes).length">
            字段属性：{{ attributes(value.field) }}
          </p>
          <p v-if="value.definition">
            有效定义：{{ value.definition.type }} · 枚举
            {{ value.definition.enumeration ?? '无' }} · 范围 {{ value.definition.range ?? '无' }}
            <span v-if="Object.keys(value.definition.attributes).length">
              · {{ attributes(value.definition) }}</span
            >
          </p>
        </div>
      </div>
    </template>
  </VCard>
</template>
