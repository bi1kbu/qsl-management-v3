<script setup lang="ts">
import { Dialog, Toast, VAlert, VButton, VCard } from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import type { CallsignInstance, RequestFailure } from '../api'
import { applicationSettingsApi, type ApplicationSettings } from '../application-settings-api'
import { writeFailure } from '../request-failure'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'
import RequestState from '../components/RequestState.vue'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const saved = useScopedRequest<ApplicationSettings>()
const form = ref({
  eyeballEnabled: false,
  qslEnabled: false,
  publicQueryEnabled: true,
  maxEyeballDesigns: '2',
  verifyEmailEnabled: false,
})
const baseline = ref(JSON.stringify(form.value))
const dirty = computed(() => JSON.stringify(form.value) !== baseline.value)
const busy = ref(false)
const error = ref('')
const success = ref('')
const canManage = computed(() => props.instance.permissions.manageGrants)
const disabled = computed(
  () =>
    busy.value ||
    saved.loading.value ||
    !canManage.value ||
    !!saved.data.value?.auditPending ||
    props.instance.auditPending,
)
useUnsavedForm(
  dirty,
  computed(() => busy.value || saved.loading.value),
)
function publicLink(kind: 'eyeball' | 'qsl' | 'query') {
  const paths = { eyeball: '/online_eyeball', qsl: '/qsl_card', query: '/cards/page' }
  const url = new URL(paths[kind], window.location.origin)
  url.searchParams.set('callsignId', props.instance.callsignId)
  return url.toString()
}
async function copyLink(kind: 'eyeball' | 'qsl' | 'query') {
  try {
    await navigator.clipboard.writeText(publicLink(kind))
    Toast.success('链接已复制')
  } catch {
    error.value = '无法复制链接，请从下方链接手动复制。'
  }
}
function accept(value: ApplicationSettings) {
  saved.data.value = value
  form.value = {
    eyeballEnabled: value.eyeballEnabled,
    qslEnabled: value.qslEnabled,
    publicQueryEnabled: value.publicQueryEnabled,
    maxEyeballDesigns: String(value.maxEyeballDesigns),
    verifyEmailEnabled: value.verifyEmailEnabled,
  }
  baseline.value = JSON.stringify(form.value)
}
async function read() {
  if (busy.value || !canManage.value) return
  error.value = ''
  success.value = ''
  const value = await saved.run(() => applicationSettingsApi.get(props.instance.callsignId))
  if (value) accept(value)
  if (saved.failure.value?.forbidden) emit('access-denied', saved.failure.value)
}
function reload() {
  if (dirty.value)
    Dialog.warning({
      title: '重新读取卡片申请设置？',
      description: '尚未保存的修改会被替换。',
      confirmText: '重新读取',
      cancelText: '保留输入',
      showCancel: true,
      onConfirm: read,
    })
  else void read()
}
async function write(retry: boolean) {
  const current = saved.data.value
  if (!current || busy.value || saved.loading.value || !canManage.value) return
  const count = Number(form.value.maxEyeballDesigns)
  if (
    !retry &&
    (!/^\d+$/.test(form.value.maxEyeballDesigns) ||
      !Number.isSafeInteger(count) ||
      count < 1 ||
      count > 2147483647)
  ) {
    error.value = '最多卡款种数须为有效正整数。'
    return
  }
  busy.value = true
  error.value = ''
  success.value = ''
  try {
    accept(
      await (retry
        ? applicationSettingsApi.retry(props.instance.callsignId)
        : applicationSettingsApi.save(props.instance.callsignId, {
            ...form.value,
            maxEyeballDesigns: count,
            version: current.version,
          })),
    )
    success.value = retry ? '审计已补记。' : '卡片申请设置已保存。'
  } catch (cause) {
    const failure = writeFailure(cause)
    error.value = failure.message
    if (failure.forbidden) emit('access-denied', failure)
  } finally {
    busy.value = false
  }
}
watch(
  () => props.instance.callsignId,
  () => {
    saved.clear()
    error.value = ''
    success.value = ''
    void read()
  },
  { immediate: true },
)
</script>
<template>
  <div class="qsl-max-w-3xl qsl-space-y-4">
    <VAlert
      v-if="!canManage"
      type="info"
      title="仅当前所有者或超管可以管理卡片申请设置"
      :closable="false"
    />
    <template v-else>
      <RequestState :loading="saved.loading.value" :failure="saved.failure.value" @retry="reload" />
      <VAlert v-if="error" type="error" :title="error" :closable="false" />
      <VAlert v-if="success" type="success" :title="success" :closable="false" />
      <VCard v-if="saved.data.value" title="公开查询与卡片申请">
        <form class="qsl-space-y-4" @submit.prevent="write(false)">
          <fieldset :disabled="disabled" class="qsl-space-y-4">
            <FormKit
              outer-class="!qsl-py-0"
              v-model="form.publicQueryEnabled"
              type="checkbox"
              label="开放 QSL 前台查询"
              help="正常实例默认开放。访客可按呼号查看通联和卡片收发状态。公开查询与卡片申请分别设置。"
            />
            <FormKit
              outer-class="!qsl-py-0"
              v-model="form.eyeballEnabled"
              type="checkbox"
              label="开放线上眼球换卡"
            />
            <FormKit
              outer-class="!qsl-py-0"
              v-model="form.qslEnabled"
              type="checkbox"
              label="开放实体 QSL 卡申请"
            />
            <FormKit
              outer-class="!qsl-py-0"
              v-model="form.verifyEmailEnabled"
              type="checkbox"
              label="提交申请前验证邮箱"
              help="两类申请均须填写邮箱。启用后须通过验证码验证才可提交；请先配置 Halo 邮件服务。"
            />
            <FormKit
              outer-class="!qsl-py-0"
              v-model="form.maxEyeballDesigns"
              type="number"
              label="每次眼球申请最多卡款种数"
              min="1"
              max="2147483647"
              step="1"
              :delay="0"
              help="每款一张；调整不会改变已提交申请的数量。"
            />
          </fieldset>
          <p class="qsl-text-sm qsl-text-gray-600">
            开放卡片申请后，申请页会显示本呼号基本资料中的收件人、通信地址、国家／地区、邮编、电话和邮箱。前台查询不展示这些联系资料。
          </p>
          <VButton
            :route="{ name: 'QslCallsignProfile', query: { callsignId: instance.callsignId } }"
            :disabled="busy"
            >核对基本资料</VButton
          >
          <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
            <VButton
              type="secondary"
              class="btn-success"
              :loading="busy"
              :disabled="disabled || !dirty"
              @click="write(false)"
              >保存设置</VButton
            >
            <VButton :disabled="busy || saved.loading.value" @click="reload">重新读取</VButton>
            <VButton v-if="saved.data.value.auditPending" :disabled="busy" @click="write(true)"
              >补记审计</VButton
            >
          </div>
        </form>
      </VCard>
      <VCard v-if="saved.data.value" title="公开入口链接">
        <div class="qsl-space-y-4">
          <div
            v-for="kind in ['query', 'eyeball', 'qsl'] as const"
            :key="kind"
            class="qsl-space-y-2"
          >
            <div class="qsl-flex qsl-flex-wrap qsl-items-center qsl-justify-between qsl-gap-2">
              <span class="qsl-font-medium">{{
                kind === 'query'
                  ? 'QSL 前台查询'
                  : kind === 'eyeball'
                    ? '线上眼球换卡'
                    : '实体 QSL 卡申请'
              }}</span>
              <VButton @click="copyLink(kind)">复制链接</VButton>
            </div>
            <a
              :href="publicLink(kind)"
              target="_blank"
              rel="noopener noreferrer"
              class="qsl-break-all qsl-text-sm qsl-text-blue-600"
              >{{ publicLink(kind) }}</a
            >
            <p
              v-if="
                !(kind === 'query'
                  ? saved.data.value.publicQueryEnabled
                  : kind === 'eyeball'
                    ? saved.data.value.eyeballEnabled
                    : saved.data.value.qslEnabled)
              "
              class="qsl-text-sm qsl-text-gray-500"
            >
              {{ kind === 'query' ? '已关闭公开查询。' : '尚未开放，访客打开后会显示暂不可申请。' }}
            </p>
          </div>
        </div>
      </VCard>
    </template>
  </div>
</template>
