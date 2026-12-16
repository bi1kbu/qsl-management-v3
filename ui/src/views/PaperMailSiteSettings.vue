<script setup lang="ts">
import { Dialog, Toast, VAlert, VButton, VCard, VPageHeader } from '@halo-dev/components'
import { computed, onMounted, ref } from 'vue'
import { writeFailure } from '../api'
import { paperMailApi, type PaperMailSiteSettings } from '../paper-mail-api'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'
import RequestState from '../components/RequestState.vue'
import PageHeaderContext from '../components/PageHeaderContext.vue'

const state = useScopedRequest<PaperMailSiteSettings>()
const autoEnabled = ref(false)
const busy = ref(false)
const error = ref('')
const needsReload = ref(false)
const dirty = computed(
  () => !!state.data.value && autoEnabled.value !== state.data.value.autoEnabled,
)
useUnsavedForm(dirty, busy)
function accept(value: PaperMailSiteSettings) {
  state.data.value = value
  autoEnabled.value = value.autoEnabled
  needsReload.value = false
}
async function load() {
  const value = await state.run(paperMailApi.siteSettings)
  if (value) accept(value)
}
onMounted(load)
function reload() {
  if (dirty.value)
    Dialog.warning({
      title: '重新读取自动通知设置？',
      description: '未保存的调整将被服务器当前设置替换。',
      confirmText: '重新读取',
      cancelText: '保留输入',
      showCancel: true,
      onConfirm: load,
    })
  else void load()
}
async function save(retryAudit = false) {
  if (busy.value || !state.data.value) return
  busy.value = true
  error.value = ''
  try {
    accept(
      retryAudit
        ? await paperMailApi.retrySiteAudit()
        : await paperMailApi.saveSiteSettings({
            version: state.data.value.version,
            autoEnabled: autoEnabled.value,
          }),
    )
    Toast.success(retryAudit ? '审计已补记。' : '纸卡自动通知设置已保存。')
  } catch (cause) {
    error.value = writeFailure(cause).message
    needsReload.value = true
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <section>
    <VPageHeader title="纸卡自动通知"
      ><template #actions><PageHeaderContext scope="全站" /></template
    ></VPageHeader>
    <div class="qsl-space-y-4 qsl-p-4">
      <RequestState :loading="state.loading.value" :failure="state.failure.value" @retry="reload" />
      <VAlert
        v-if="error"
        type="error"
        :closable="false"
        title="请核对保存结果"
        :description="error"
      />
      <VCard v-if="state.data.value" title="团队自动通知总开关">
        <p class="qsl-mb-4 qsl-text-sm qsl-text-gray-600">
          由超级管理员控制全站纸卡自动通知。各呼号的卡片业务管理者在“实体卡片 →
          纸卡邮件”设置场景策略。关闭时，自动发送策略产生的通知保留为待处理，可人工发送。启用后只自动处理新业务事件，不补发历史邮件。
        </p>
        <VAlert
          v-if="state.data.value.auditPending"
          type="warning"
          :closable="false"
          title="设置审计待补记"
        />
        <FormKit
          v-model="autoEnabled"
          type="checkbox"
          label="允许纸卡自动通知"
          :disabled="busy || needsReload || state.data.value.auditPending"
          :delay="0"
        />
        <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
          <VButton
            type="secondary"
            :disabled="busy || !dirty || needsReload || state.data.value.auditPending"
            @click="save()"
            >保存设置</VButton
          >
          <VButton :disabled="busy" @click="reload">重新读取</VButton>
          <VButton v-if="state.data.value.auditPending" :disabled="busy" @click="save(true)"
            >补记审计</VButton
          >
        </div>
      </VCard>
    </div>
  </section>
</template>
