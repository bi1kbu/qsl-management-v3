<script setup lang="ts">
import { Dialog, VAlert, VButton } from '@halo-dev/components'
import { ref } from 'vue'
import { requestFailure, writeFailure, type RequestFailure } from '../api'
import { governanceApi, type InstanceGovernanceView } from '../governance-api'

const props = defineProps<{ instance: InstanceGovernanceView }>()
const emit = defineEmits<{
  updated: [instance: InstanceGovernanceView]
  'access-denied': [failure: RequestFailure]
}>()
const saving = ref(false)
const error = ref('')
const success = ref('')
const requiresReload = ref(false)

async function refresh() {
  if (saving.value) return
  saving.value = true
  try {
    emit('updated', await governanceApi.get(props.instance.callsignId))
    requiresReload.value = false
  } catch (cause) {
    const failure = requestFailure(cause)
    error.value = failure.message
    if (failure.forbidden) emit('access-denied', failure)
  } finally {
    saving.value = false
  }
}

async function write(action: () => Promise<InstanceGovernanceView>, message: string) {
  if (saving.value || requiresReload.value) return
  saving.value = true
  error.value = ''
  success.value = ''
  try {
    emit('updated', await action())
    success.value = message
  } catch (cause) {
    const failure = writeFailure(cause)
    error.value = `${failure.message} 请核对实际状态后再操作。`
    requiresReload.value = true
    if (failure.forbidden) {
      emit('access-denied', failure)
    } else {
      try {
        emit('updated', await governanceApi.get(props.instance.callsignId))
        requiresReload.value = false
      } catch (readCause) {
        const readFailure = requestFailure(readCause)
        error.value += ` 重新读取失败：${readFailure.message}`
        if (readFailure.forbidden) emit('access-denied', readFailure)
      }
    }
  } finally {
    saving.value = false
  }
}

function confirmBlock() {
  const instance = props.instance
  if (saving.value || requiresReload.value || instance.auditPending) return
  const blocked = !instance.blocked
  Dialog.warning({
    title: blocked ? '确认封锁此实例？' : '确认解除实例封锁？',
    description: `${instance.callsign}（${instance.callsignId}）：${
      blocked
        ? '封锁后，已有卡片按当前有效授权完整续办，原收件确认链接继续有效；新建卡片及其他业务写入暂停，不恢复已撤销或失效的共享授权。库存和已寄送事实保持不变。'
        : '解封后恢复按当前有效授权办理其他业务；已有卡片续办和原收件确认链接继续有效。已撤销或失效的共享授权不会自动恢复，库存和已寄送事实保持不变。'
    }`,
    confirmText: blocked ? '确认封锁' : '确认解封',
    confirmType: blocked ? 'danger' : 'primary',
    cancelText: '取消',
    showCancel: true,
    onConfirm: () => {
      if (props.instance.version !== instance.version) return
      return write(
        () => governanceApi.setBlocked(instance.callsignId, { version: instance.version, blocked }),
        blocked ? '实例已封锁。' : '实例已解封。',
      )
    },
  })
}
</script>

<template>
  <div class="qsl-space-y-3">
    <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
      <VButton
        size="sm"
        :route="{ name: 'QslCallsignAssignment', query: { callsignId: instance.callsignId } }"
        >更换所有者</VButton
      >
      <VButton
        size="sm"
        :type="instance.blocked ? 'default' : 'danger'"
        :loading="saving"
        :disabled="saving || requiresReload || instance.auditPending"
        @click="confirmBlock"
        >{{ instance.blocked ? '解除封锁' : '封锁实例' }}</VButton
      >
      <VButton
        v-if="instance.auditPending"
        size="sm"
        :disabled="saving || requiresReload"
        @click="write(() => governanceApi.retryAudit(instance.callsignId), '已完成审计补记。')"
        >补记审计</VButton
      >
      <VButton v-if="requiresReload" size="sm" :disabled="saving" @click="refresh"
        >重新读取实际状态</VButton
      >
    </div>
    <p v-if="instance.auditPending" class="qsl-text-xs qsl-text-gray-500">
      审计待补记，完成后可继续封锁或解封。
    </p>
    <VAlert
      v-if="error"
      :closable="false"
      type="error"
      title="请核对实际状态"
      :description="error"
      role="alert"
    />
    <VAlert v-if="success" :closable="false" type="success" :title="success" role="status" />
  </div>
</template>
