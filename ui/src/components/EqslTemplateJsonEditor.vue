<script setup lang="ts">
import { VAlert, VButton, VCard } from '@halo-dev/components'

const text = defineModel<string>({ required: true })
defineProps<{
  readOnly: boolean
  dirty: boolean
  checking: boolean
  applied: boolean
  error?: string
}>()
const emit = defineEmits<{ confirm: []; reset: [] }>()
</script>

<template>
  <VCard>
    <details>
      <summary class="qsl-cursor-pointer qsl-text-sm qsl-font-medium">
        模板 JSON
        <span v-if="dirty" class="qsl-ml-2 qsl-text-xs qsl-text-amber-700">有未应用修改</span>
      </summary>
      <div class="qsl-mt-3 qsl-space-y-3">
        <FormKit
          v-model="text"
          type="textarea"
          label="模板 JSON 内容"
          input-class="qsl-font-mono qsl-text-sm"
          :rows="12"
          :delay="0"
          :readonly="readOnly"
          :spellcheck="false"
        />
        <template v-if="!readOnly || checking">
          <p class="qsl-text-xs qsl-text-gray-600">
            表单变动会更新 JSON。手动修改后，核验并应用会替换当前表单内容。
          </p>
          <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
            <VButton
              type="secondary"
              :disabled="!dirty || readOnly"
              :loading="checking"
              @click="emit('confirm')"
              >核验并应用</VButton
            >
            <VButton :disabled="!dirty || readOnly" @click="emit('reset')">恢复为当前表单</VButton>
          </div>
        </template>
        <VAlert v-if="error" type="error" :closable="false" :title="error" role="alert" />
        <p v-else-if="applied" role="status" class="qsl-text-sm qsl-text-gray-600">
          <slot name="applied">已应用到表单。完成编辑后，请保存模板。</slot>
        </p>
      </div>
    </details>
  </VCard>
</template>
