<script setup lang="ts">
import { Dialog, VAlert, VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, onMounted, onUnmounted, ref } from 'vue'
import {
  profileClaimApi,
  claimStates,
  selfWriteUnknown,
  type ClaimReview,
  type ClaimDecision,
} from '../self-profile-api'
import { writeFailure } from '../request-failure'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'
import ListCardHeader from './ListCardHeader.vue'
import ListPagination from './ListPagination.vue'
import RequestState from './RequestState.vue'
import ProfileInvitationRevocation from './ProfileInvitationRevocation.vue'

const props = defineProps<{ superuser: boolean }>()
const emit = defineEmits<{ denied: [] }>()
const records = useScopedRequest<Awaited<ReturnType<typeof profileClaimApi.list>>>()
const settings = useScopedRequest<Awaited<ReturnType<typeof profileClaimApi.settings>>>()
const detail = useScopedRequest<ClaimReview>()
const revocation = ref<InstanceType<typeof ProfileInvitationRevocation>>()
function setRevocation(value: unknown) {
  revocation.value = value as InstanceType<typeof ProfileInvitationRevocation> | undefined
}
const state = ref('PENDING')
const appliedState = ref('PENDING')
const page = ref(1)
const selectedId = ref<string>()
const reason = ref('')
const busy = ref(false)
const error = ref('')
const email = ref('')
const settingsBlocked = ref(false)
const pending = ref<{ id: string; action: 'approve' | 'reject' | 'revoke'; input: ClaimDecision }>()
const dirty = computed(
  () =>
    !!reason.value ||
    !!pending.value ||
    (!!settings.data.value && email.value !== (settings.data.value.reviewEmail || '')),
)
useUnsavedForm(dirty, busy)
let active = true
onUnmounted(() => {
  active = false
})
async function close() {
  if (busy.value) return false
  if (revocation.value && !(await revocation.value.close())) return false
  if (!dirty.value) return true
  return new Promise<boolean>((resolve) =>
    Dialog.warning({
      title: '离开当前审核？',
      description: '未提交的说明和邮箱修改会丢失。结果待核对时应先读取原申请。',
      confirmText: '离开',
      cancelText: '继续核对',
      showCancel: true,
      onConfirm: () => {
        if (!active || busy.value) {
          resolve(false)
          return
        }
        reason.value = ''
        pending.value = undefined
        email.value = settings.data.value?.reviewEmail || ''
        resolve(true)
      },
      onCancel: () => resolve(false),
    }),
  )
}
defineExpose({ close })
async function load() {
  if (revocation.value && !(await revocation.value.close())) return
  await records.run(() => profileClaimApi.list(appliedState.value, page.value))
  if (records.failure.value?.forbidden) emit('denied')
}
async function filter() {
  if (!(await close())) return
  appliedState.value = state.value
  selectedId.value = undefined
  detail.clear()
  reason.value = ''
  pending.value = undefined
  page.value = 1
  await load()
}
async function changePage(value: number) {
  if (!(await close())) return
  selectedId.value = undefined
  detail.clear()
  reason.value = ''
  pending.value = undefined
  page.value = value
  await load()
}
async function open(id: string) {
  if (!(await close())) return
  const closing = selectedId.value === id
  selectedId.value = undefined
  detail.clear()
  reason.value = ''
  pending.value = undefined
  if (closing) return
  selectedId.value = id
  await detail.run(() => profileClaimApi.get(id))
  if (detail.failure.value?.forbidden) emit('denied')
}
async function reread() {
  if (busy.value || !selectedId.value) return
  if (revocation.value && !(await revocation.value.close())) return
  const result = await detail.run(() => profileClaimApi.get(selectedId.value!))
  if (result) {
    pending.value = undefined
    reason.value = ''
    error.value = ''
  }
  if (detail.failure.value?.forbidden) emit('denied')
}
async function submit(command: NonNullable<typeof pending.value>) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    const result = await profileClaimApi.decide(command.id, command.action, command.input)
    if (!active) return
    detail.data.value = result
    pending.value = undefined
    reason.value = ''
    await load()
  } catch (cause) {
    if (!active) return
    const failure = writeFailure(cause)
    error.value = failure.message
    if (selfWriteUnknown(cause)) pending.value = command
    if (failure.forbidden) {
      detail.clear()
      emit('denied')
    }
  } finally {
    if (active) busy.value = false
  }
}
function decide(action: 'approve' | 'reject' | 'revoke') {
  const value = detail.data.value
  if (!value || busy.value || pending.value || value.auditPending) return
  if (action !== 'approve' && !reason.value.trim()) {
    error.value = '拒绝或撤销时须填写理由。'
    return
  }
  const command = {
    id: value.claimId,
    action,
    input: {
      version: value.version,
      businessRevision: value.businessRevision,
      reason: reason.value || null,
    },
  }
  Dialog.warning({
    title:
      action === 'approve'
        ? '确认已核实本人材料并批准？'
        : action === 'reject'
          ? '拒绝这项认领申请？'
          : '撤销这项认领？',
    description:
      action === 'approve'
        ? `${value.username} 将可维护 ${value.subject} 的联系资料；不授予后台或实例业务权限。`
        : `${value.username} · ${value.subject}。撤销后不能再维护本人资料，既有资料和历史仍保留。`,
    confirmText:
      action === 'approve' ? '核实并批准' : action === 'reject' ? '拒绝申请' : '撤销认领',
    confirmType: action === 'approve' ? 'primary' : 'danger',
    showCancel: true,
    onConfirm: () => {
      if (active && detail.data.value === value && !busy.value) void submit(command)
    },
  })
}
async function retryAudit() {
  if (!detail.data.value || busy.value) return
  busy.value = true
  error.value = ''
  try {
    const result = await profileClaimApi.retry(detail.data.value.claimId)
    if (active) {
      detail.data.value = result
      await load()
    }
  } catch (cause) {
    if (active) error.value = writeFailure(cause).message
  } finally {
    if (active) busy.value = false
  }
}
async function loadSettings() {
  if (!props.superuser || busy.value) return
  const value = await settings.run(profileClaimApi.settings)
  if (value) {
    email.value = value.reviewEmail || ''
    settingsBlocked.value = false
  }
}
async function saveSettings(retry = false) {
  if (!props.superuser || !settings.data.value || busy.value || settingsBlocked.value) return
  if (!retry && !email.value.trim()) {
    error.value = '请填写审核邮箱。'
    return
  }
  busy.value = true
  error.value = ''
  try {
    const result = await (retry
      ? profileClaimApi.retrySettings()
      : profileClaimApi.saveSettings(settings.data.value.version, email.value))
    if (active) {
      settings.data.value = result
      email.value = result.reviewEmail || ''
    }
  } catch (cause) {
    if (active) {
      error.value = writeFailure(cause).message
      settingsBlocked.value = true
    }
  } finally {
    if (active) busy.value = false
  }
}
onMounted(() => {
  void load()
  void loadSettings()
})
</script>
<template>
  <div class="qsl-space-y-4">
    <VAlert v-if="error" :closable="false" type="error" title="操作未完成" :description="error" />
    <VCard v-if="superuser" title="统一审核邮箱">
      <RequestState
        :loading="settings.loading.value"
        :failure="settings.failure.value"
        @retry="loadSettings"
      />
      <form
        v-if="settings.data.value"
        class="qsl-max-w-3xl qsl-space-y-3"
        @submit.prevent="saveSettings()"
      >
        <FormKit
          v-model="email"
          type="email"
          label="审核收件邮箱 *"
          :delay="0"
          :disabled="busy || settingsBlocked || settings.data.value.auditPending"
          help="申请人自行通过邮件发送材料；插件不保存证件文件。"
        />
        <div class="qsl-flex qsl-gap-2">
          <VButton
            type="secondary"
            :disabled="busy || settingsBlocked || settings.data.value.auditPending"
            @click="saveSettings()"
            >保存审核邮箱</VButton
          >
          <VButton :disabled="busy" @click="loadSettings">重新读取邮箱</VButton
          ><VButton
            v-if="settings.data.value.auditPending"
            :disabled="busy || settingsBlocked"
            @click="saveSettings(true)"
            >补记设置审计</VButton
          >
        </div>
      </form>
    </VCard>
    <VCard :body-class="['!qsl-p-0']">
      <template #header>
        <ListCardHeader title="认领申请">
          <FormKit
            v-model="state"
            type="select"
            label="审核状态"
            label-class="qsl-sr-only"
            aria-label="审核状态"
            outer-class="qsl-w-36 qsl-max-w-full !qsl-m-0 !qsl-py-0"
            :disabled="busy"
            :options="[
              { label: '全部', value: '' },
              ...Object.entries(claimStates).map(([value, label]) => ({ value, label })),
            ]"
            :delay="0"
          />
          <VButton :disabled="busy" @click="filter">应用筛选</VButton>
          <VButton :disabled="busy" @click="load">刷新记录</VButton>
        </ListCardHeader>
      </template>
      <RequestState
        :loading="records.loading.value"
        :failure="records.failure.value"
        @retry="load"
      />
      <VEmpty
        v-if="records.data.value && !records.data.value.items.length"
        title="没有符合条件的认领申请"
        message="可切换审核状态查看其他记录。"
      />
      <ul v-if="records.data.value" class="qsl-divide-y qsl-divide-gray-100">
        <li v-for="item in records.data.value.items" :key="item.claimId">
          <div class="qsl-list-row">
            <div>
              <strong class="qsl-text-sm">{{ item.subject }}</strong>
              <p class="qsl-text-xs qsl-text-gray-500">
                {{ item.username }} · {{ claimStates[item.state]
                }}{{ item.auditPending ? ' · 审计待补记' : '' }}
              </p>
            </div>
            <VButton size="sm" :disabled="busy" @click="open(item.claimId)">{{
              selectedId === item.claimId ? '收起' : '核对与审核'
            }}</VButton>
          </div>
          <div v-if="selectedId === item.claimId" class="qsl-space-y-3 qsl-p-4">
            <RequestState
              :loading="detail.loading.value"
              :failure="detail.failure.value"
              @retry="reread"
            />
            <template v-if="detail.data.value">
              <p class="qsl-text-sm">
                申请编号：{{ item.claimId }} · 账号：{{ detail.data.value.username }} · 呼号：{{
                  detail.data.value.subject
                }}
              </p>
              <p class="qsl-break-all qsl-text-sm">
                账号创建身份：{{ detail.data.value.accountCreatedAt }}
              </p>
              <p v-if="detail.data.value.reason" class="qsl-whitespace-pre-wrap qsl-text-sm">
                申请说明：{{ detail.data.value.reason }}
              </p>
              <p v-if="detail.data.value.reviewReason" class="qsl-whitespace-pre-wrap qsl-text-sm">
                审核说明：{{ detail.data.value.reviewReason }}
              </p>
              <p class="qsl-text-sm">请在审核邮箱中按申请编号核对本人发送的操作证、执照等材料。</p>
              <FormKit
                v-if="['PENDING', 'APPROVED'].includes(detail.data.value.state)"
                v-model="reason"
                type="textarea"
                label="审核说明／拒绝或撤销理由"
                :disabled="busy || !!pending || detail.data.value.auditPending"
                :delay="0"
              />
              <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
                <VButton v-if="pending" type="secondary" :disabled="busy" @click="submit(pending)"
                  >重试原审核</VButton
                >
                <template v-else-if="!detail.data.value.auditPending">
                  <VButton
                    v-if="detail.data.value.state === 'PENDING'"
                    type="secondary"
                    :disabled="busy"
                    @click="decide('approve')"
                    >核实并批准</VButton
                  >
                  <VButton
                    v-if="detail.data.value.state === 'PENDING'"
                    type="danger"
                    :disabled="busy"
                    @click="decide('reject')"
                    >拒绝申请</VButton
                  >
                  <VButton
                    v-if="detail.data.value.state === 'APPROVED'"
                    type="danger"
                    :disabled="busy"
                    @click="decide('revoke')"
                    >撤销认领</VButton
                  >
                </template>
                <VButton v-if="detail.data.value.auditPending" :disabled="busy" @click="retryAudit"
                  >补记审核审计</VButton
                >
                <VButton :disabled="busy" @click="reread">重新读取核对</VButton>
              </div>
              <ProfileInvitationRevocation
                :key="`${detail.data.value.username}:${detail.data.value.accountCreatedAt}`"
                :ref="setRevocation"
                :account="{
                  username: detail.data.value.username,
                  createdAt: detail.data.value.accountCreatedAt,
                }"
                @denied="$emit('denied')"
              />
            </template>
          </div>
        </li>
      </ul>
      <template v-if="records.data.value" #footer
        ><ListPagination
          :page="page"
          :size="20"
          :total="records.data.value.total"
          @change="changePage"
      /></template>
    </VCard>
  </div>
</template>
