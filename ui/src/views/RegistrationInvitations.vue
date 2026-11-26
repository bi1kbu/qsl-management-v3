<script setup lang="ts">
import { Dialog, IconTeam, VAlert, VButton, VCard, VEmpty, VPageHeader } from '@halo-dev/components'
import { computed, onMounted, onUnmounted, ref } from 'vue'
import {
  invitationApi,
  invitationCommand,
  selfWriteUnknown,
  type InvitationCommand,
  type RegistrationInvitation,
} from '../self-profile-api'
import { writeFailure } from '../request-failure'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'
import ListCardHeader from '../components/ListCardHeader.vue'
import RequestState from '../components/RequestState.vue'
import ListPagination from '../components/ListPagination.vue'

const records = useScopedRequest<Awaited<ReturnType<typeof invitationApi.list>>>()
const busy = ref(false)
const error = ref('')
const message = ref('')
const pending = ref<InvitationCommand>()
const codes = ref<Record<string, string>>({})
const selectedId = ref<string>()
const page = ref(1)
const mustRead = ref(false)
const maxUses = ref<number | string>(1)
const expiresAt = ref('')
const now = ref(Date.now())
let clockTimer: number | undefined
const dirty = computed(() => !!pending.value)
useUnsavedForm(dirty, busy)
const states: Record<RegistrationInvitation['state'], string> = {
  AVAILABLE: '可使用',
  EXPIRED: '已过期',
  REVOKED: '已撤销',
  REVOKING: '撤销办理中',
  REGISTERING: '注册处理中',
  UNKNOWN: '结果待核对',
  USED: '次数已用完',
}
async function load() {
  const result = await records.run(() => invitationApi.list(page.value))
  if (result) {
    mustRead.value = false
    for (const id of Object.keys(codes.value)) {
      const item = result.items.find((value) => value.id === id)
      if (
        !result.eligible ||
        (item && ['EXPIRED', 'REVOKED', 'REVOKING', 'USED'].includes(item.state))
      )
        delete codes.value[id]
    }
  } else if (records.failure.value?.forbidden) codes.value = {}
}
async function changePage(value: number) {
  if (busy.value) return
  page.value = value
  selectedId.value = undefined
  await load()
}
async function create() {
  if (busy.value || !records.data.value?.eligible || mustRead.value) return
  if (!pending.value && records.data.value.activeCount >= records.data.value.maxActive) return
  error.value = ''
  message.value = ''
  if (!pending.value) {
    const command = invitationCommand()
    if (records.data.value.canConfigureLimits) {
      const count = Number(maxUses.value)
      if (!Number.isInteger(count) || count < 1 || count > 2147483647) {
        error.value = '可使用次数须为 1 到 2147483647 之间的整数。'
        return
      }
      command.maxUses = count
      if (expiresAt.value) {
        const time = Date.parse(expiresAt.value)
        if (!Number.isFinite(time) || time <= Date.now()) {
          error.value = '失效时间须晚于当前时间。'
          return
        }
        command.expiresAt = new Date(time).toISOString()
      }
    }
    pending.value = command
  }
  busy.value = true
  try {
    const value = await invitationApi.create(pending.value)
    codes.value[value.id] = pending.value.token
    pending.value = undefined
    selectedId.value = value.id
    page.value = 1
    await load()
  } catch (cause) {
    error.value = writeFailure(cause).message
    if (!selfWriteUnknown(cause)) pending.value = undefined
  } finally {
    busy.value = false
  }
}
async function act(action: () => Promise<RegistrationInvitation>) {
  if (busy.value || mustRead.value) return
  busy.value = true
  error.value = ''
  message.value = ''
  try {
    await action()
    await load()
  } catch (cause) {
    error.value = writeFailure(cause).message
    mustRead.value = true
  } finally {
    busy.value = false
  }
}
function revoke(item: RegistrationInvitation) {
  if (busy.value || pending.value || mustRead.value) return
  Dialog.warning({
    title: '撤销这个邀请码？',
    description: '撤销后原邀请链接不可再用于注册；已经注册的账号保持原状。',
    confirmText: '撤销邀请码',
    confirmType: 'danger',
    showCancel: true,
    onConfirm: () => act(() => invitationApi.revoke(item)),
  })
}
function invitationLink(code: string) {
  return `${window.location.origin}/qsl/invite#${code}`
}
async function copy(value: string, label: '邀请码' | '邀请链接') {
  try {
    await navigator.clipboard.writeText(value)
    message.value = `${label}已复制，请发送给受邀人。`
  } catch {
    message.value = `无法自动复制，请选中下方的${label}手动复制。`
  }
}
function openClaimPage() {
  window.location.assign('/uc/qsl-profile')
}
function time(value: string | null) {
  return value ? new Date(value).toLocaleString() : '未记录'
}
function canShare(item: RegistrationInvitation) {
  return item.state === 'AVAILABLE' && !item.auditPending && Date.parse(item.expiresAt) > now.value
}
function remainingTime(item: RegistrationInvitation) {
  if (item.state !== 'AVAILABLE') return ''
  const createdAt = Date.parse(item.createdAt)
  const expiresAt = Date.parse(item.expiresAt)
  if (!Number.isFinite(createdAt) || !Number.isFinite(expiresAt) || expiresAt <= createdAt)
    return ''

  const remainingMs = expiresAt - Math.max(createdAt, now.value)
  if (remainingMs <= 0) return '按本地时间已到期'
  const minutes = Math.floor(remainingMs / 60_000)
  if (minutes === 0) return '剩余不足 1 分钟'
  const units: [number, string][] = [
    [Math.floor(minutes / 1440), '天'],
    [Math.floor((minutes % 1440) / 60), '小时'],
    [minutes % 60, '分钟'],
  ]
  const duration = units
    .filter(([amount]) => amount !== 0)
    .map(([amount, unit]) => `${amount} ${unit}`)
  return `剩余 ${duration.join(' ')}`
}
onMounted(() => {
  void load()
  clockTimer = window.setInterval(() => (now.value = Date.now()), 30_000)
})
onUnmounted(() => window.clearInterval(clockTimer))
</script>
<template>
  <section class="qsl-min-w-0">
    <VPageHeader title="邀请注册"
      ><template #icon><IconTeam /></template
    ></VPageHeader>
    <div class="qsl-space-y-4 qsl-p-4">
      <p class="qsl-text-sm qsl-text-gray-500">
        超级管理员可设置邀请码的可使用次数和失效时间。其他邀请人须至少有一个有效认领，每码限一次，有效期
        7 天。每人最多同时保留 5
        个有效邀请码。受邀人填写的呼号在注册成功时直接认领，请只向已核实身份的人员发出邀请。
      </p>
      <VAlert v-if="error" :closable="false" type="error" title="操作未完成" :description="error" />
      <VAlert
        v-if="message"
        :closable="false"
        type="info"
        title="分享邀请"
        :description="message"
      />
      <VCard :body-class="['!qsl-p-0']">
        <template #header
          ><ListCardHeader title="我的邀请码"
            ><div class="qsl-list-toolbar">
              <VButton :disabled="busy" @click="load">重新读取</VButton>
              <VButton
                type="secondary"
                :loading="busy"
                :disabled="
                  busy ||
                  mustRead ||
                  !records.data.value?.eligible ||
                  (!pending && records.data.value.activeCount >= records.data.value.maxActive)
                "
                @click="create"
                >{{ pending ? '重试原邀请码' : '生成邀请码' }}</VButton
              >
            </div></ListCardHeader
          ></template
        >
        <RequestState
          :loading="records.loading.value"
          :failure="records.failure.value"
          @retry="load"
        />
        <div v-if="records.data.value" class="qsl-p-4 qsl-space-y-2 qsl-text-sm">
          <p v-if="records.data.value.eligible">
            有效邀请码：{{ records.data.value.activeCount }}／{{ records.data.value.maxActive }}
          </p>
          <p v-else-if="records.data.value.unavailableReason">
            {{ records.data.value.unavailableReason }}
          </p>
          <div v-else class="qsl-flex qsl-flex-wrap qsl-items-center qsl-gap-2">
            <p>完成本人呼号认领后即可邀请注册。</p>
            <VButton size="sm" type="secondary" @click="openClaimPage">去认领呼号</VButton>
          </div>
          <div
            v-if="records.data.value.eligible && records.data.value.canConfigureLimits"
            class="qsl-grid qsl-gap-3 sm:qsl-grid-cols-2"
          >
            <FormKit
              v-model="maxUses"
              type="number"
              label="可使用次数"
              min="1"
              max="2147483647"
              step="1"
              :delay="0"
              :disabled="busy || !!pending"
            />
            <FormKit
              v-model="expiresAt"
              type="datetime-local"
              label="失效时间（本地）"
              help="留空时有效期为 7 天。到期或用完次数即失效。"
              :delay="0"
              :disabled="busy || !!pending"
            />
          </div>
          <p v-if="pending">上次生成结果待核对，请点击「重试原邀请码」。</p>
          <p>请在离开页面前复制邀请码或链接。忘记保存时，可撤销原码再生成。时间按本地时区显示。</p>
        </div>
        <VEmpty
          v-if="records.data.value && !records.data.value.items.length"
          title="尚无邀请码"
          message="符合资格后可生成邀请链接。"
        />
        <ul v-if="records.data.value" class="qsl-divide-y qsl-divide-gray-100">
          <li v-for="item in records.data.value.items" :key="item.id">
            <div class="qsl-list-row">
              <div>
                <strong class="qsl-text-sm">{{ states[item.state] }}</strong>
                <p class="qsl-text-xs qsl-text-gray-500">
                  失效时间：{{ time(item.expiresAt) }}
                  <span class="qsl-ml-2">{{ remainingTime(item) }}</span>
                  <span v-if="item.auditPending"> · 审计待补记</span>
                </p>
                <p class="qsl-text-xs qsl-text-gray-500">
                  已用 {{ item.usedCount }}／{{ item.maxUses }} 次
                </p>
              </div>
              <VButton
                size="sm"
                @click="selectedId = selectedId === item.id ? undefined : item.id"
                >{{ selectedId === item.id ? '收起' : '查看' }}</VButton
              >
            </div>
            <div v-if="selectedId === item.id" class="qsl-p-4 qsl-space-y-3 qsl-text-sm">
              <p>创建时间：{{ time(item.createdAt) }}</p>
              <p v-if="item.usedBy">最近注册账号：{{ item.usedBy }} · {{ time(item.usedAt) }}</p>
              <p v-if="item.reason">{{ item.reason }}</p>
              <template v-if="codes[item.id] && canShare(item)">
                <FormKit
                  :model-value="codes[item.id]"
                  type="text"
                  label="邀请码"
                  readonly
                  :delay="0"
                />
                <FormKit
                  :model-value="invitationLink(codes[item.id])"
                  type="text"
                  label="邀请链接"
                  readonly
                  :delay="0"
                />
                <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
                  <VButton type="secondary" @click="copy(codes[item.id], '邀请码')">
                    复制邀请码
                  </VButton>
                  <VButton
                    type="secondary"
                    @click="copy(invitationLink(codes[item.id]), '邀请链接')"
                    >复制邀请链接</VButton
                  >
                </div>
              </template>
              <p v-else-if="canShare(item)">如果忘记保存邀请码或链接，可撤销此码后重新生成。</p>
              <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
                <VButton
                  v-if="item.auditPending"
                  :disabled="busy || mustRead || !!pending"
                  @click="act(() => invitationApi.retry(item.id))"
                  >补记审计</VButton
                >
                <VButton
                  v-if="item.state === 'AVAILABLE' && !item.auditPending"
                  type="danger"
                  :disabled="busy || mustRead || !!pending"
                  @click="revoke(item)"
                  >撤销邀请码</VButton
                >
              </div>
            </div>
          </li>
        </ul>
        <template v-if="records.data.value" #footer
          ><ListPagination
            :page="page"
            :size="records.data.value.size"
            :total="records.data.value.total"
            @change="changePage"
        /></template>
      </VCard>
    </div>
  </section>
</template>
