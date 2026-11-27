<script setup lang="ts">
import {
  Dialog,
  IconSettings,
  Toast,
  VAlert,
  VButton,
  VCard,
  VPageHeader,
} from '@halo-dev/components'
import { onMounted, ref } from 'vue'
import PageHeaderContext from '../components/PageHeaderContext.vue'
import RequestState from '../components/RequestState.vue'
import { eqslFontApi, type EqslFont } from '../eqsl-font-api'
import { writeFailure } from '../request-failure'
import { useScopedRequest } from '../use-scoped-request'

const fonts = useScopedRequest<EqslFont[]>()
const fileInput = ref<HTMLInputElement>()
const file = ref<File>()
const busy = ref(false)
const error = ref('')
const load = () => fonts.run(eqslFontApi.list)
onMounted(load)

function selectFile(event: Event) {
  file.value = (event.target as HTMLInputElement).files?.[0]
}

async function perform(action: () => Promise<EqslFont>, message: string) {
  if (busy.value) return
  error.value = ''
  busy.value = true
  try {
    await action()
    Toast.success(message)
    await load()
  } catch (cause) {
    const failure = writeFailure(cause)
    error.value = failure.message
    await load()
  } finally {
    busy.value = false
  }
}

function upload() {
  const selected = file.value
  if (!selected) return
  if (selected.size > 24 * 1024 * 1024) {
    error.value = '字体文件不能超过 24 MiB。'
    return
  }
  return perform(async () => {
    const result = await eqslFontApi.upload(selected)
    file.value = undefined
    if (fileInput.value) fileInput.value.value = ''
    return result
  }, '字体已保存。')
}

function disable(font: EqslFont) {
  Dialog.warning({
    title: `停用「${font.label}」？`,
    description: '停用后将从可选字体中移除。已引用该字体的文本框仍可预览和制卡。',
    confirmText: '停用字体',
    confirmType: 'danger',
    cancelText: '取消',
    showCancel: true,
    onConfirm: () => perform(() => eqslFontApi.disable(font.id), '字体已停用。'),
  })
}
</script>

<template>
  <section class="qsl-min-w-0">
    <VPageHeader title="电子卡字体">
      <template #icon><IconSettings /></template>
      <template #actions><PageHeaderContext scope="全站" /></template>
    </VPageHeader>
    <div class="qsl-space-y-4 qsl-p-4">
      <VAlert v-if="error" type="error" :closable="false" title="操作未完成" :description="error" />
      <VCard v-if="fonts.data.value" title="上传字体">
        <form class="qsl-space-y-3" @submit.prevent="upload">
          <label class="qsl-flex qsl-flex-col qsl-gap-2 qsl-text-sm">
            字体文件
            <input
              ref="fileInput"
              type="file"
              accept=".ttf,.otf"
              :disabled="busy"
              @change="selectFile"
            />
          </label>
          <p class="qsl-text-sm qsl-text-gray-600">
            支持单字体 TTF、OTF，每个文件最多 24 MiB。请上传获得使用许可的字体。
          </p>
          <VButton type="secondary" :loading="busy" :disabled="busy || !file" @click="upload"
            >上传字体</VButton
          >
        </form>
      </VCard>
      <VCard title="全站字体">
        <RequestState :loading="fonts.loading.value" :failure="fonts.failure.value" @retry="load" />
        <ul v-if="fonts.data.value?.length" class="qsl-divide-y qsl-divide-gray-100">
          <li v-for="font in fonts.data.value" :key="font.id" class="qsl-list-row">
            <div class="qsl-min-w-0">
              <strong class="qsl-break-words">{{ font.label }}</strong>
              <p class="qsl-text-sm qsl-text-gray-600">
                {{ font.builtIn ? '内置默认' : font.enabled ? '已启用' : '已停用' }} ·
                {{ (font.size / 1024 / 1024).toFixed(2) }} MiB
                <span v-if="font.auditPending"> · 审计待补记</span>
              </p>
            </div>
            <VButton
              v-if="font.auditPending"
              size="sm"
              :disabled="busy"
              @click="perform(() => eqslFontApi.retryAudit(font.id), '审计已补记。')"
              >补记审计</VButton
            >
            <VButton
              v-else-if="font.enabled && !font.builtIn"
              type="danger"
              size="sm"
              :disabled="busy"
              @click="disable(font)"
              >停用</VButton
            >
          </li>
        </ul>
      </VCard>
    </div>
  </section>
</template>
