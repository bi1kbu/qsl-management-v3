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
const links = ref<Record<string, string>>({})
const selectedId = ref<string>()
const page = ref(1)
const mustRead = ref(false)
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
  USED: '已使用',
}
async function load() {
  const result = await records.run(() => invitationApi.list(page.value))
  if (result) {
    mustRead.value = false
    for (const id of Object.keys(links.value)) {
      const item = result.items.find((value) => value.id === id)
      if (!result.eligible || (item && item.state !== 'AVAILABLE')) delete links.value[id]
    }
  } else if (records.failure.value?.forbidden) links.value = {}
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
  pending.value ??= invitationCommand()
  busy.value = true
  error.value = ''
  message.value = ''
  try {
    const value = await invitationApi.create(pending.value)
    links.value[value.id] = `${window.location.origin}/qsl/invite#${pending.value.token}`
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
async function copy(id: string) {
  const link = links.value[id]
  if (!link) return
  try {
    await navigator.clipboard.writeText(link)
    message.value = '邀请链接已复制，请自行发送给受邀人。'
  } catch {
    message.value = '无法自动复制，请选中下方邀请链接手动复制。'
  }
}
function time(value: string | null) {
  return value ? new Date(value).toLocaleString() : '未记录'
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
        账号正常且至少有一个有效认领时可邀请。每码仅供一人注册，同时最多保留5个未用且未过期的码。受邀人仍须单独申请呼号认领。
      </p>
      <VAlert v-if="error" :closable="false" type="error" title="操作未完成" :description="error" />
      <VAlert
        v-if="message"
        :closable="false"
        type="info"
        title="邀请链接"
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
          <p>
            {{
              records.data.value.eligible
                ? `当前未用名额：${records.data.value.activeCount}／${records.data.value.maxActive}`
                : records.data.value.unavailableReason ||
                  '当前没有邀请资格；可先在“我的呼号”中完成认领。'
            }}
          </p>
          <p v-if="pending">
            上次生成结果待核对，已保留原码和请求编号。请重试原请求；刷新或离开页面后无法找回原码。
          </p>
          <p>
            原码仅保留在本次页面内存中，刷新后无法恢复；未保存链接时可撤销旧码后重新生成。以下时间为浏览器本地时间。
          </p>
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
              </div>
              <VButton
                size="sm"
                @click="selectedId = selectedId === item.id ? undefined : item.id"
                >{{ selectedId === item.id ? '收起' : '查看' }}</VButton
              >
            </div>
            <div v-if="selectedId === item.id" class="qsl-p-4 qsl-space-y-3 qsl-text-sm">
              <p>创建时间：{{ time(item.createdAt) }}</p>
              <p v-if="item.usedBy">注册账号：{{ item.usedBy }} · {{ time(item.usedAt) }}</p>
              <p v-if="item.reason">{{ item.reason }}</p>
              <template v-if="links[item.id] && item.state === 'AVAILABLE' && !item.auditPending">
                <FormKit
                  :model-value="links[item.id]"
                  type="text"
                  label="邀请链接"
                  readonly
                  :delay="0"
                />
                <VButton type="secondary" @click="copy(item.id)">复制邀请链接</VButton>
              </template>
              <p v-else-if="item.state === 'AVAILABLE' && !item.auditPending">
                原码不保存在列表中。若没有保留链接，请撤销此码后重新生成。
              </p>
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
