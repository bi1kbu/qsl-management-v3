<script setup lang="ts">
import { Dialog, VAlert, VButton, VCard } from '@halo-dev/components'
import { computed, onMounted, ref, watch } from 'vue'
import { writeFailure, type CallsignInstance, type RequestFailure } from '../api'
import { eqslQrzApi, type EqslQrzInput, type EqslQrzSettings } from '../eqsl-qrz-api'
import RequestState from '../components/RequestState.vue'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'
import { commandMustKeepOriginal } from '../received-card-api'
import { displayInstant, displayTimeText } from '../time-display'
import { useTimeDisplay } from '../use-time-display'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const saved = useScopedRequest<EqslQrzSettings>()
const { timeZone } = useTimeDisplay()
const form = ref({
  method: 'XML' as 'XML' | 'WEB',
  xmlAction: 'KEEP' as 'KEEP' | 'REPLACE' | 'CLEAR',
  username: '',
  password: '',
  webAction: 'KEEP' as 'KEEP' | 'REPLACE' | 'CLEAR',
  cookie: '',
})
const baseline = ref(JSON.stringify(form.value))
const busy = ref(false)
const uncertain = ref(false)
const verified = ref(false)
const error = ref('')
const success = ref('')
const canRead = computed(
  () => props.instance.permissions.p03Operate || props.instance.permissions.p03Manage,
)
const canManage = computed(() => props.instance.permissions.p03Manage && !props.instance.blocked)
const dirty = computed(() => uncertain.value || baseline.value !== JSON.stringify(form.value))
const disabled = computed(
  () =>
    !canManage.value ||
    busy.value ||
    saved.loading.value ||
    uncertain.value ||
    Boolean(saved.data.value?.auditPending),
)
useUnsavedForm(
  dirty,
  computed(() => busy.value || saved.loading.value),
)
const actionOptions = [
  { value: 'KEEP', label: '保留现有配置' },
  { value: 'REPLACE', label: '替换凭据' },
  { value: 'CLEAR', label: '清除凭据' },
]
watch(
  canManage,
  (allowed) => {
    if (!allowed) {
      form.value.xmlAction = 'KEEP'
      form.value.webAction = 'KEEP'
      form.value.username = ''
      form.value.password = ''
      form.value.cookie = ''
    }
  },
  { flush: 'sync' },
)
watch(
  () => form.value.xmlAction,
  (action) => {
    if (action !== 'REPLACE') {
      form.value.password = ''
      form.value.username = ''
    }
  },
)
watch(
  () => form.value.webAction,
  (action) => {
    if (action !== 'REPLACE') form.value.cookie = ''
  },
)
watch(dirty, (value) => {
  if (value) success.value = ''
})
watch(saved.failure, (failure) => {
  if (failure?.forbidden) emit('access-denied', failure)
})

function accept(value: EqslQrzSettings) {
  saved.data.value = value
  form.value = {
    method: value.method,
    xmlAction: 'KEEP',
    username: '',
    password: '',
    webAction: 'KEEP',
    cookie: '',
  }
  baseline.value = JSON.stringify(form.value)
}
async function read() {
  if (busy.value || !canRead.value) return
  error.value = ''
  const value = await saved.run(() => eqslQrzApi.get(props.instance.callsignId))
  if (!value) return
  if (uncertain.value) verified.value = true
  else accept(value)
}
onMounted(read)
function reload() {
  if (uncertain.value || !dirty.value) {
    void read()
    return
  }
  Dialog.warning({
    title: '重新读取 QRZ 设置？',
    description: '将清除尚未保存的修改，以及刚填写的密码和 Cookie。',
    confirmText: '重新读取',
    cancelText: '保留输入',
    showCancel: true,
    onConfirm: read,
  })
}
function resumeEditing() {
  if (!uncertain.value || !verified.value || !saved.data.value || busy.value) return
  Dialog.warning({
    title: '已核对当前配置，重新编辑？',
    description:
      '仍无法确认上次是否换好了密码或 Cookie。重新编辑将清除刚填写的内容。如需确认更新，请选择替换并重新输入。',
    confirmText: '重新编辑',
    cancelText: '继续核对',
    showCancel: true,
    onConfirm: () => {
      if (!saved.data.value) return
      accept(saved.data.value)
      uncertain.value = false
      verified.value = false
      error.value = ''
    },
  })
}
function save() {
  if (disabled.value || !dirty.value || !saved.data.value) return
  if (form.value.xmlAction === 'CLEAR' || form.value.webAction === 'CLEAR') {
    Dialog.warning({
      title: '清除所选 QRZ 凭据？',
      description:
        '清除 XML 凭据后需重新配置账号；清除网页会话后仅查询公开页面。所选读取方式仍会保存。',
      confirmText: '清除并保存',
      confirmType: 'danger',
      cancelText: '保留输入',
      showCancel: true,
      onConfirm: write,
    })
  } else void write()
}
async function write() {
  const current = saved.data.value
  if (!current || disabled.value || !dirty.value) return
  const input: EqslQrzInput = {
    version: current.version,
    businessRevision: current.businessRevision,
    method: form.value.method,
    xml:
      form.value.xmlAction === 'REPLACE'
        ? { action: 'REPLACE', username: form.value.username, password: form.value.password }
        : { action: form.value.xmlAction },
    web:
      form.value.webAction === 'REPLACE'
        ? { action: 'REPLACE', cookie: form.value.cookie }
        : { action: form.value.webAction },
  }
  busy.value = true
  error.value = ''
  success.value = ''
  try {
    const value = await eqslQrzApi.update(props.instance.callsignId, input)
    accept(value)
    success.value = value.auditPending ? 'QRZ 设置已保存，审计待补记。' : 'QRZ 设置已保存。'
  } catch (cause) {
    const failure = writeFailure(cause)
    uncertain.value = commandMustKeepOriginal(false, failure.status)
    verified.value = false
    error.value = failure.message
    if (failure.forbidden) emit('access-denied', failure)
  } finally {
    busy.value = false
  }
}
async function retryAudit() {
  if (!saved.data.value?.auditPending || !canManage.value || busy.value) return
  busy.value = true
  error.value = ''
  try {
    const value = await eqslQrzApi.retryAudit(props.instance.callsignId)
    if (uncertain.value) {
      saved.data.value = value
      verified.value = true
    } else accept(value)
  } catch (cause) {
    const failure = writeFailure(cause)
    error.value = failure.message
    if (failure.forbidden) emit('access-denied', failure)
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <div class="qsl-space-y-4">
    <VAlert v-if="!canRead" :closable="false" type="info" title="当前无 QRZ 使用权限" />
    <RequestState :loading="saved.loading.value" :failure="saved.failure.value" @retry="read" />
    <VAlert v-if="error" :closable="false" type="error" title="未能完成操作" :description="error" />
    <VAlert v-if="success" :closable="false" type="success" :title="success" />
    <VAlert
      v-if="uncertain"
      :closable="false"
      type="warning"
      title="保存结果尚未确认"
      description="上次保存结果尚未确认。请先重新读取设置。页面只显示密码和 Cookie 是否已配置，无法确认具体内容。"
    >
      <template #actions>
        <VButton :disabled="busy || saved.loading.value" @click="read">读取当前配置</VButton>
        <VButton :disabled="!verified || busy || saved.loading.value" @click="resumeEditing"
          >核对后重新编辑</VButton
        >
      </template>
    </VAlert>
    <template v-if="saved.data.value && canRead">
      <VAlert
        v-if="saved.data.value.auditPending"
        :closable="false"
        type="warning"
        title="配置已保存，审计待补记"
        description="补记完成后可继续修改与查询。"
      >
        <template #actions
          ><VButton v-if="canManage" :disabled="busy" @click="retryAudit"
            >重试审计</VButton
          ></template
        >
      </VAlert>
      <VCard title="QRZ 查询设置">
        <div class="qsl-space-y-4">
          <p class="qsl-text-sm qsl-text-gray-600">
            本实例共用配置，按所选来源查询，失败不会自动切换来源。密码和 Cookie 不回显。
          </p>
          <p class="qsl-text-sm">
            当前保存：{{ saved.data.value.method === 'XML' ? '官方 XML' : '网页' }} · XML
            {{
              saved.data.value.xmlConfigured
                ? `已配置（${saved.data.value.xmlUsername || '账号不可用'}）`
                : '未配置'
            }}
            · 网页会话 {{ saved.data.value.webConfigured ? '已配置' : '未配置（使用公开页面）' }}
          </p>
          <p v-if="saved.data.value.updatedAt" class="qsl-text-xs qsl-text-gray-500">
            {{ saved.data.value.updatedBy }} ·
            {{ displayTimeText(displayInstant(saved.data.value.updatedAt, timeZone)) }}
          </p>
          <FormKit
            v-model="form.method"
            type="select"
            label="读取方式"
            :options="[
              { value: 'XML', label: '官方 XML 接口' },
              { value: 'WEB', label: '网页内容' },
            ]"
            :disabled="disabled"
          />
          <template v-if="canManage">
            <FormKit
              v-model="form.xmlAction"
              type="select"
              label="XML 账号凭据"
              :options="actionOptions"
              :disabled="disabled"
            />
            <template v-if="form.xmlAction === 'REPLACE'">
              <FormKit
                v-model="form.username"
                type="text"
                label="QRZ 用户名"
                :maxlength="128"
                autocomplete="off"
                :disabled="disabled"
              />
              <FormKit
                v-model="form.password"
                type="password"
                label="QRZ 密码"
                :maxlength="1024"
                autocomplete="new-password"
                :disabled="disabled"
              />
            </template>
            <FormKit
              v-model="form.webAction"
              type="select"
              label="网页会话凭据"
              :options="actionOptions"
              :disabled="disabled"
            />
            <FormKit
              v-if="form.webAction === 'REPLACE'"
              v-model="form.cookie"
              type="password"
              label="本人已登录会话的 Cookie（网页公开查询可不配置）"
              :maxlength="16384"
              autocomplete="new-password"
              :disabled="disabled"
              help="完整 Cookie 请求头值，不含换行。只供本实例查询使用。"
            />
          </template>
          <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
            <VButton
              v-if="canManage"
              :type="
                form.xmlAction === 'CLEAR' || form.webAction === 'CLEAR' ? 'danger' : 'secondary'
              "
              :disabled="disabled || !dirty"
              :loading="busy"
              @click="save"
              >保存设置</VButton
            >
            <VButton :disabled="busy || saved.loading.value" @click="reload">重新读取</VButton>
          </div>
        </div>
      </VCard>
    </template>
  </div>
</template>
