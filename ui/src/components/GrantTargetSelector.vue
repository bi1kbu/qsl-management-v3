<script setup lang="ts">
import { VAlert, VButton } from '@halo-dev/components'
import { ref, watch } from 'vue'
import { grantApi } from '../grant-api'
import { writeFailure, type RequestFailure } from '../api'
const props = defineProps<{ callsignId: string; disabled: boolean }>()
const emit = defineEmits<{
  select: [username: string]
  'access-denied': [failure: RequestFailure]
}>()
const username = ref('')
const target = ref<Awaited<ReturnType<typeof grantApi.target>>>()
const loading = ref(false)
const error = ref('')
watch(username, () => {
  target.value = undefined
  emit('select', '')
  error.value = ''
})
async function check() {
  if (loading.value || props.disabled || !username.value.trim()) return
  loading.value = true
  target.value = undefined
  emit('select', '')
  const checked = username.value.trim()
  try {
    const result = await grantApi.target(props.callsignId, checked)
    if (username.value.trim() !== checked) return
    target.value = result
    if (result.eligible) emit('select', result.username)
  } catch (cause) {
    const failure = writeFailure(cause)
    error.value = failure.message
    if (failure.forbidden) emit('access-denied', failure)
  } finally {
    loading.value = false
  }
}
</script>
<template>
  <div class="qsl-mb-4 qsl-space-y-3">
    <FormKit
      v-model="username"
      type="text"
      label="目标准确用户名 *"
      :delay="0"
      :disabled="disabled || loading"
      help="输入 Halo 登录用户名，查验账号身份和授权资格后保存。"
    />
    <VButton :loading="loading" :disabled="disabled || loading || !username.trim()" @click="check"
      >查验账号</VButton
    >
    <VAlert v-if="error" :closable="false" type="error" title="账号查验失败" :description="error" />
    <VAlert
      v-if="target"
      :closable="false"
      :type="target.eligible ? 'info' : 'warning'"
      :title="`${target.displayName || target.username} · ${target.username}`"
      :description="
        target.eligible
          ? '请核对目标账号与下方节点权限，然后保存授权。'
          : '此账号当前不符合共享授权条件。'
      "
    />
  </div>
</template>
