<script setup lang="ts">
import { VButton, VModal } from '@halo-dev/components'
import { computed, ref } from 'vue'
import type { CallsignInstance, RequestFailure } from '../api'
import type { QsoFilters } from '../qso-query'
import QsoExportPanel from './QsoExportPanel.vue'
import QsoImportPanel from './QsoImportPanel.vue'

const props = defineProps<{
  instance: CallsignInstance
  canImport: boolean
  exportOptions?: { filters: QsoFilters; selectedIds: string[]; total: number }
}>()
const emit = defineEmits<{
  close: []
  'access-denied': [failure: RequestFailure]
  'import-started': []
  'import-completed': []
}>()
const mode = ref<'import' | 'export'>(props.canImport ? 'import' : 'export')
const batchId = ref('')
const imports = ref<InstanceType<typeof QsoImportPanel>>()
const exports = ref<InstanceType<typeof QsoExportPanel>>()
const busy = computed(() => !!imports.value?.busy || !!exports.value?.busy)
</script>

<template>
  <VModal
    title="导入导出"
    :width="1000"
    :mount-to-body="true"
    :layer-closable="false"
    @close="!busy && emit('close')"
  >
    <div class="qsl-space-y-4">
      <div v-if="canImport && exportOptions" class="qsl-flex qsl-flex-wrap qsl-gap-2">
        <VButton
          :type="mode === 'import' ? 'primary' : 'secondary'"
          :aria-pressed="mode === 'import'"
          :disabled="busy"
          @click="mode = 'import'"
          >导入 ADIF</VButton
        >
        <VButton
          :type="mode === 'export' ? 'primary' : 'secondary'"
          :aria-pressed="mode === 'export'"
          :disabled="busy"
          @click="mode = 'export'"
          >导出日志</VButton
        >
      </div>
      <QsoImportPanel
        v-if="canImport"
        v-show="mode === 'import'"
        ref="imports"
        :instance="instance"
        :batch-id="batchId"
        embedded
        @open-batch="batchId = $event"
        @access-denied="emit('access-denied', $event)"
        @import-started="emit('import-started')"
        @import-completed="emit('import-completed')"
      />
      <QsoExportPanel
        v-if="exportOptions"
        v-show="mode === 'export'"
        ref="exports"
        :instance="instance"
        :filters="exportOptions.filters"
        :selected-ids="exportOptions.selectedIds"
        :total="exportOptions.total"
        @access-denied="emit('access-denied', $event)"
      />
    </div>
    <template #footer>
      <div class="qsl-flex qsl-gap-2">
        <VButton
          v-if="mode === 'export'"
          :disabled="!exports?.canDownload"
          :loading="exports?.busy"
          @click="exports?.download()"
          >下载文件</VButton
        >
        <VButton type="secondary" :disabled="busy" @click="emit('close')">关闭</VButton>
      </div>
    </template>
  </VModal>
</template>
