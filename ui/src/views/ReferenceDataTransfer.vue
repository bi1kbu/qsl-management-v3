<script setup lang="ts">
import { Dialog, IconSettings, VAlert, VButton, VCard, VPageHeader } from '@halo-dev/components'
import { onScopeDispose, ref } from 'vue'
import PageHeaderContext from '../components/PageHeaderContext.vue'
import {
  referenceTransferApi,
  referenceTransferFailure,
  type ReferenceDataset,
  type SkippedEntry,
} from '../reference-transfer-api'
import { saveFile } from '../save-download'

const datasets = [
  {
    id: 'equipment',
    label: '品牌型号库',
    filename: 'qsl-equipment-catalog.json',
    help: '包含品牌和正式型号。现有名称或别名冲突时跳过。',
  },
  {
    id: 'bureaus',
    label: '卡片局名录',
    filename: 'qsl-bureaus.json',
    help: '包含正式卡片局及启用状态。同名、同国家或地区、同地址的条目会跳过。',
  },
  {
    id: 'profiles',
    label: '呼号档案',
    filename: 'qsl-shared-profiles.json',
    help: '包含联系资料、地址组和曾用资料。若档案引用型号或卡片局，请先导入对应名录。',
  },
] as const
type Dataset = (typeof datasets)[number]

const fileInput = ref<HTMLInputElement>()
const fileDataset = ref<Dataset>()
const selected = ref<Dataset>()
const busy = ref<{ dataset: ReferenceDataset; action: 'import' | 'export' }>()
const failure = ref('')
const done = ref<{ message: string; skipped: SkippedEntry[] }>()
const visibleCount = ref(30)
let disposed = false
onScopeDispose(() => (disposed = true))

function selectFile(dataset: Dataset) {
  if (busy.value) return
  fileDataset.value = dataset
  fileInput.value?.click()
}

function chooseFile(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  const dataset = fileDataset.value
  input.value = ''
  if (!dataset || !file || busy.value) return
  if (file.size > 8 * 1024 * 1024) {
    selected.value = dataset
    done.value = undefined
    failure.value = '资料文件不能超过 8 MiB。'
    return
  }
  Dialog.warning({
    title: `导入${dataset.label}？`,
    description: `从「${file.name}」新增资料。与现有资料冲突的条目会跳过。`,
    confirmText: '确认导入',
    cancelText: '取消',
    showCancel: true,
    onConfirm: () => importFile(dataset, file),
  })
}

async function importFile(dataset: Dataset, file: File) {
  if (busy.value || disposed) return
  selected.value = dataset
  failure.value = ''
  done.value = undefined
  busy.value = { dataset: dataset.id, action: 'import' }
  visibleCount.value = 30
  try {
    done.value = await referenceTransferApi.import(dataset.id, file)
  } catch (cause) {
    const error = await referenceTransferFailure(cause)
    failure.value =
      !error.forbidden &&
      (error.status === undefined || error.status === 409 || error.status >= 500)
        ? `${error.message} 排除问题后可重传同一文件，已保存的条目会跳过。`
        : error.message
  } finally {
    busy.value = undefined
  }
}

async function exportFile(dataset: Dataset) {
  if (busy.value) return
  selected.value = dataset
  failure.value = ''
  done.value = undefined
  busy.value = { dataset: dataset.id, action: 'export' }
  try {
    const file = await referenceTransferApi.download(dataset.id)
    if (!disposed) saveFile(file, dataset.filename)
  } catch (cause) {
    failure.value = (await referenceTransferFailure(cause)).message
  } finally {
    busy.value = undefined
  }
}
</script>

<template>
  <section class="qsl-min-w-0">
    <VPageHeader title="导入与导出">
      <template #icon><IconSettings /></template>
      <template #actions><PageHeaderContext scope="全站" /></template>
    </VPageHeader>
    <div class="qsl-mx-auto qsl-max-w-6xl qsl-space-y-4 qsl-p-4">
      <p class="qsl-text-sm qsl-text-gray-600">
        选择要交换的资料，使用 UTF-8 JSON 文件。需要保存整套业务时，请使用「备份与恢复」。
      </p>
      <input
        ref="fileInput"
        type="file"
        accept=".json,application/json"
        hidden
        @change="chooseFile"
      />
      <VCard v-for="dataset in datasets" :key="dataset.id" :title="dataset.label">
        <div class="qsl-space-y-3 qsl-text-sm qsl-text-gray-600">
          <p>{{ dataset.help }}</p>
          <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
            <VButton
              :disabled="!!busy"
              :loading="busy?.dataset === dataset.id && busy.action === 'import'"
              @click="selectFile(dataset)"
            >
              导入
            </VButton>
            <VButton
              :disabled="!!busy"
              :loading="busy?.dataset === dataset.id && busy.action === 'export'"
              @click="exportFile(dataset)"
            >
              导出
            </VButton>
          </div>
          <template v-if="selected?.id === dataset.id">
            <VAlert
              v-if="failure"
              :closable="false"
              type="error"
              title="资料操作未完成"
              :description="failure"
            />
            <template v-if="done">
              <p role="status" class="qsl-text-sm">{{ done.message }}</p>
              <details v-if="done.skipped.length" class="qsl-text-sm">
                <summary>查看跳过的条目</summary>
                <ul class="qsl-mt-2 qsl-space-y-1">
                  <li v-for="item in done.skipped.slice(0, visibleCount)" :key="item.row">
                    第 {{ item.row }} 条 {{ item.name }} · {{ item.reason }}
                  </li>
                </ul>
                <VButton
                  v-if="visibleCount < done.skipped.length"
                  size="sm"
                  class="qsl-mt-2"
                  @click="visibleCount += 30"
                >
                  显示更多
                </VButton>
              </details>
            </template>
          </template>
        </div>
      </VCard>
    </div>
  </section>
</template>
