<script setup lang="ts">
import { Dialog, Toast, VAlert, VButton, VModal } from '@halo-dev/components'
import { computed, watch } from 'vue'
import type { RequestFailure } from '../api'
import { useGridMapEditor } from '../use-grid-map-editor'
import { useUnsavedForm } from '../use-unsaved-form'
import RequestState from './RequestState.vue'

const props = defineProps<{ callsignId: string | null }>()
const emit = defineEmits<{
  close: [refresh: boolean]
  'access-denied': [failure: RequestFailure]
}>()
const { request, draft, busy, error, dirty, needsReload, attemptedWrite, read, write } =
  useGridMapEditor(props.callsignId)
const site = computed(() => props.callsignId === null)
useUnsavedForm(
  dirty,
  computed(() => busy.value || request.loading.value),
)
watch(request.failure, (failure) => {
  if (failure?.forbidden) emit('access-denied', failure)
})
void read()

function close() {
  if (busy.value) return
  const finish = () => emit('close', attemptedWrite.value)
  if (!dirty.value) return finish()
  Dialog.warning({
    title: '放弃未保存的地图设置？',
    description: '已保存的设置不会改变。',
    showCancel: true,
    confirmText: '放弃修改',
    cancelText: '继续编辑',
    onConfirm: finish,
  })
}
function reload() {
  if (busy.value || request.loading.value) return
  if (!dirty.value) return void read()
  Dialog.warning({
    title: '重新读取地图设置？',
    description: '未保存的开关选择将被服务器当前设置替换。',
    showCancel: true,
    confirmText: '重新读取',
    cancelText: '保留选择',
    onConfirm: read,
  })
}
async function save(retry = false) {
  if (await write(retry)) {
    Toast.success(retry ? '审计已补记。' : '地图设置已保存。')
    emit('close', true)
  }
}
</script>
<template>
  <VModal
    :title="site ? '全站地图设置' : '呼号地图设置'"
    :width="560"
    :mount-to-body="true"
    :layer-closable="false"
    @close="close"
  >
    <div class="qsl-space-y-4">
      <RequestState
        :loading="request.loading.value"
        :failure="request.failure.value"
        @retry="reload"
      />
      <VAlert v-if="error" type="error" :title="error" :closable="false" />
      <template v-if="request.data.value">
        <VAlert
          v-if="!request.data.value.canManage"
          type="info"
          title="当前账号只能查看地图设置"
          :closable="false"
        />
        <VAlert
          v-if="request.data.value.auditPending"
          type="warning"
          title="设置审计待补记，请完成补记后再修改"
          :closable="false"
        />
        <FormKit
          v-model="draft"
          type="checkbox"
          :label="site ? '全站地图显示对方呼号' : '公开本呼号网格地图'"
          :disabled="
            busy ||
            request.loading.value ||
            !request.data.value.canManage ||
            request.data.value.auditPending ||
            needsReload
          "
          outer-class="!qsl-py-0"
        />
        <p class="qsl-text-sm qsl-text-gray-600">
          {{
            site
              ? '关闭时仅公开四位网格和通联记录数，服务端不返回对方呼号。开启后，所有实例参与统计的对方呼号都可在全站地图中查看。'
              : '开放时展示四位网格、通联记录数和对方呼号。关闭此页面后，本实例仍参与全站地图统计；封锁实例也仍参与全站统计。'
          }}
        </p>
        <p v-if="site" class="qsl-text-sm qsl-text-gray-600">
          全站统计独立于各实例的地图开关，仅超级管理员可以修改此设置。
        </p>
      </template>
    </div>
    <template #footer>
      <div class="qsl-flex qsl-flex-wrap qsl-gap-3">
        <VButton
          type="secondary"
          class="btn-success"
          :loading="busy"
          :disabled="
            busy ||
            request.loading.value ||
            !dirty ||
            !request.data.value?.canManage ||
            request.data.value?.auditPending ||
            needsReload
          "
          @click="save()"
          >保存设置</VButton
        >
        <VButton
          v-if="request.data.value?.auditPending && request.data.value.canManage"
          :disabled="busy || request.loading.value || needsReload"
          @click="save(true)"
          >补记审计</VButton
        >
        <VButton :disabled="busy || request.loading.value" @click="reload">重新读取</VButton>
        <VButton :disabled="busy" @click="close">取消</VButton>
      </div>
    </template>
  </VModal>
</template>
