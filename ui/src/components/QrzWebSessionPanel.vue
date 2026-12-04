<script setup lang="ts">
import { Dialog, Toast, VAlert, VButton, VCard } from '@halo-dev/components'
import { computed, onMounted, ref, watch } from 'vue'
import { eqslQrzApi, type QrzWebSession, type QrzWebUpdate } from '../eqsl-qrz-api'
import { requestFailure } from '../request-failure'
import { useScopedRequest } from '../use-scoped-request'
import RequestState from './RequestState.vue'

const emit = defineEmits<{ change: [value: QrzWebSession | undefined] }>()
const props = defineProps<{ expired: boolean; batchRunning: boolean; startExpanded?: boolean }>()
const session = useScopedRequest<QrzWebSession>()
const channel = ref<'LOGIN' | 'COOKIE'>('LOGIN')
const username = ref('')
const password = ref('')
const cookie = ref('')
const batchInterval = ref<string | number>('')
const intervalSeconds = computed(() =>
  String(batchInterval.value ?? '').trim() ? Number(batchInterval.value) : Number.NaN,
)
const validInterval = computed(
  () => Number.isSafeInteger(intervalSeconds.value) && intervalSeconds.value >= 0,
)
const busy = ref(false)
const error = ref('')
const expanded = ref(Boolean(props.startExpanded))
const disabled = computed(
  () =>
    props.batchRunning || busy.value || session.loading.value || session.data.value?.auditPending,
)
const complete = computed(() =>
  channel.value === 'LOGIN' ? username.value.trim() && password.value : cookie.value.trim(),
)

watch(session.data, (value) => {
  if (value) batchInterval.value = value.batchIntervalSeconds
  emit('change', value)
})
watch([session.data, session.failure, () => props.expired], ([value, failure, expired]) => {
  if (failure || expired || error.value) expanded.value = true
  else if (value)
    expanded.value = Boolean(props.startExpanded) || !value.webConfigured || value.auditPending
})
watch(channel, reset)
onMounted(read)

function reset() {
  username.value = ''
  password.value = ''
  cookie.value = ''
}

async function read() {
  if (props.batchRunning || busy.value) return
  reset()
  error.value = ''
  await session.run(eqslQrzApi.webSession)
}

async function update(action: QrzWebUpdate['action']) {
  const saved = session.data.value
  if (!saved || disabled.value) return
  const version = { version: saved.version, businessRevision: saved.businessRevision }
  if (action === 'BATCH_INTERVAL') {
    if (validInterval.value)
      await persist({ ...version, action, batchIntervalSeconds: intervalSeconds.value })
    return
  }
  if (action !== 'CLEAR' && !complete.value) return
  const input: QrzWebUpdate =
    action === 'LOGIN'
      ? { ...version, action, username: username.value.trim(), password: password.value }
      : action === 'COOKIE'
        ? { ...version, action, cookie: cookie.value.trim() }
        : { ...version, action }
  reset()
  await persist(input)
}

async function persist(input: QrzWebUpdate) {
  busy.value = true
  error.value = ''
  try {
    session.data.value = await eqslQrzApi.updateWebSession(input)
    const message = {
      CLEAR: '个人网页会话已清除。',
      LOGIN: '个人网页会话已保存。',
      COOKIE: '个人网页会话已保存。',
      BATCH_INTERVAL: '批量建档查询间隔已保存。',
    }
    Toast.success(message[input.action])
  } catch (cause) {
    const failure = requestFailure(cause)
    error.value = failure.message
    expanded.value = true
    if (failure.status === 409 || failure.status === 503) {
      await session.run(eqslQrzApi.webSession)
    }
  } finally {
    busy.value = false
  }
}

function clear() {
  Dialog.warning({
    title: '清除本人的 QRZ 网页会话？',
    confirmText: '清除会话',
    confirmType: 'danger',
    cancelText: '保留会话',
    showCancel: true,
    onConfirm: () => update('CLEAR'),
  })
}

async function retryAudit() {
  if (props.batchRunning || busy.value || !session.data.value?.auditPending) return
  busy.value = true
  error.value = ''
  try {
    session.data.value = await eqslQrzApi.retryWebAudit()
  } catch (cause) {
    error.value = requestFailure(cause).message
    expanded.value = true
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <VCard>
    <details
      :open="expanded"
      @toggle="expanded = ($event.currentTarget as HTMLDetailsElement).open"
    >
      <summary class="qsl-cursor-pointer qsl-text-sm qsl-font-semibold">我的 QRZ 网页会话</summary>
      <div class="qsl-mt-3 qsl-max-w-3xl qsl-space-y-3">
        <RequestState
          :loading="session.loading.value"
          :failure="session.failure.value"
          @retry="read"
        />
        <VAlert
          v-if="error"
          :closable="false"
          type="error"
          title="会话配置未完成"
          :description="error"
        />
        <template v-if="session.data.value">
          <p class="qsl-text-sm">
            全站读取方式为{{ session.data.value.method === 'WEB' ? '网页内容' : '官方 XML' }}。
          </p>
          <VAlert
            v-if="expired || !session.data.value.webConfigured"
            :closable="false"
            type="error"
            :title="expired ? 'QRZ 网页会话已过期' : '尚未配置 QRZ 网页会话'"
            description="使用网页查询前，请登录 QRZ 或更新 Cookie。"
          />
          <VAlert
            v-if="session.data.value.method === 'XML' && !session.data.value.xmlAvailable"
            :closable="false"
            type="info"
            title="全站 XML 凭据未就绪"
            description="请联系超级管理员检查 QRZ 邮箱查询设置。"
          />
          <VAlert
            v-if="session.data.value.auditPending"
            :closable="false"
            type="warning"
            title="会话已保存，审计待补记"
          >
            <template #actions>
              <VButton :disabled="batchRunning || busy" @click="retryAudit">补记审计</VButton>
            </template>
          </VAlert>
          <FormKit
            v-model="channel"
            type="select"
            label="配置方式"
            :options="[
              { value: 'LOGIN', label: '用 QRZ 用户名和密码登录' },
              { value: 'COOKIE', label: '直接填入 Cookie' },
            ]"
            :disabled="disabled"
          />
          <template v-if="channel === 'LOGIN'">
            <FormKit
              v-model="username"
              type="text"
              label="QRZ 用户名"
              autocomplete="off"
              :maxlength="128"
              :disabled="disabled"
            />
            <FormKit
              v-model="password"
              type="password"
              label="QRZ 密码"
              autocomplete="new-password"
              help="密码只用于本次登录，登录成功后保存个人网页会话。"
              :maxlength="1024"
              :disabled="disabled"
            />
          </template>
          <FormKit
            v-else
            v-model="cookie"
            type="password"
            label="QRZ Cookie"
            autocomplete="new-password"
            help="填写已登录的 QRZ 档案请求中 Cookie 请求头的值。"
            :maxlength="16384"
            :disabled="disabled"
          />
          <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
            <VButton :disabled="disabled || !complete" :loading="busy" @click="update(channel)">
              {{ channel === 'LOGIN' ? '登录并保存会话' : '保存 Cookie' }}
            </VButton>
            <VButton
              v-if="session.data.value.webConfigured"
              :disabled="disabled"
              type="danger"
              @click="clear"
            >
              清除个人会话
            </VButton>
            <VButton :disabled="batchRunning || busy || session.loading.value" @click="read">
              重新读取
            </VButton>
          </div>
          <form
            class="qsl-space-y-2 qsl-border-t qsl-border-gray-200 qsl-pt-3"
            @submit.prevent="update('BATCH_INTERVAL')"
          >
            <FormKit
              v-model="batchInterval"
              type="number"
              label="批量建档查询间隔（秒）"
              min="0"
              step="1"
              :delay="0"
              :disabled="disabled"
              help="网页模式下，每条处理完成后等待再查询下一条。设为 0 秒可连续查询。"
            />
            <VButton
              :disabled="
                disabled ||
                !validInterval ||
                intervalSeconds === session.data.value.batchIntervalSeconds
              "
              @click="update('BATCH_INTERVAL')"
              >保存查询间隔</VButton
            >
          </form>
        </template>
      </div>
    </details>
  </VCard>
</template>
