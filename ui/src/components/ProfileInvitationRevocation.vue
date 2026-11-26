<script setup lang="ts">
import { Dialog, VAlert, VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, onMounted, onUnmounted, ref } from 'vue'
import {
  invitationRevocationApi,
  selfWriteUnknown,
  type InvitationRevocation,
  type InvitationRevocationInput,
} from '../self-profile-api'
import { requestFailure, writeFailure } from '../request-failure'
import { useUnsavedForm } from '../use-unsaved-form'
import { useScopedRequest } from '../use-scoped-request'
import ListPagination from './ListPagination.vue'
import RequestState from './RequestState.vue'

const props = defineProps<{ account: { username: string; createdAt: string } }>()
const emit = defineEmits<{ denied: [] }>()
const records = useScopedRequest<Awaited<ReturnType<typeof invitationRevocationApi.list>>>()
const page = ref(1)
const reason = ref('')
const task = ref<InvitationRevocation>()
const pending = ref<InvitationRevocationInput>()
const busy = ref(false)
const error = ref('')
const unknown = ref(false)
const dirty = computed(() => !!pending.value || (!!reason.value && !task.value))
useUnsavedForm(dirty, busy)
let active = true
onUnmounted(() => {
  active = false
})
const states = {
  PENDING: '办理中',
  FAILED: '办理未完成',
  COMPLETED: '已完成',
  ARCHIVED: '恢复后已归档',
}
const unfinished = computed(() =>
  records.data.value?.items.some((value) => value.state === 'PENDING' || value.state === 'FAILED'),
)
async function close() {
  if (busy.value) return false
  if (!dirty.value) return true
  return new Promise<boolean>((resolve) =>
    Dialog.warning({
      title: '离开撤码办理？',
      description: pending.value
        ? '提交结果尚未确认，离开后无法继续使用本次原请求重试。建议先完成核对。'
        : '未提交的撤销原因将被丢弃；已保存的任务可从历史记录继续办理。',
      confirmText: '离开',
      cancelText: '继续办理',
      showCancel: true,
      onConfirm: () => resolve(active && !busy.value),
      onCancel: () => resolve(false),
    }),
  )
}
defineExpose({ close })
function accept(value: InvitationRevocation) {
  if (
    value.account.username !== props.account.username ||
    value.account.createdAt !== props.account.createdAt
  )
    throw new Error('该任务属于其他账号身份，请核对后重新读取。')
  task.value = value
  unknown.value = false
}
async function load() {
  await records.run(() =>
    invitationRevocationApi.list(props.account.username, props.account.createdAt, page.value),
  )
  if (records.failure.value?.forbidden) {
    task.value = undefined
    emit('denied')
  }
}
async function changePage(value: number) {
  if (!busy.value && !pending.value) {
    page.value = value
    await load()
  }
}
async function submit(command: InvitationRevocationInput) {
  if (busy.value) return
  busy.value = true
  pending.value = command
  error.value = ''
  try {
    const value = await invitationRevocationApi.create(command)
    if (!active) return
    accept(value)
    pending.value = undefined
    reason.value = ''
    page.value = 1
    await load()
  } catch (cause) {
    if (!active) return
    const failure = writeFailure(cause)
    error.value = failure.message
    if (!selfWriteUnknown(cause)) pending.value = undefined
    if (failure.forbidden) emit('denied')
  } finally {
    if (active) busy.value = false
  }
}
function create() {
  if (busy.value || pending.value || task.value || !records.data.value || unfinished.value) return
  if (!reason.value.trim()) {
    error.value = '请填写人工撤销未用邀请码的原因。'
    return
  }
  const command = {
    requestId: crypto.randomUUID(),
    username: props.account.username,
    accountCreatedAt: props.account.createdAt,
    reason: reason.value,
  }
  Dialog.warning({
    title: '撤销此账号的全部未用邀请码？',
    description: `账号：${command.username}；创建身份：${command.accountCreatedAt}。仅处理该身份在本次任务范围内的未用码；已注册账号及其本人认领不受连带影响。撤销后旧码不能恢复。`,
    confirmText: '撤销未用邀请码',
    confirmType: 'danger',
    showCancel: true,
    onConfirm: () => {
      if (
        active &&
        !busy.value &&
        command.username === props.account.username &&
        command.accountCreatedAt === props.account.createdAt
      )
        void submit(command)
    },
  })
}
async function read(id: string) {
  if (busy.value || pending.value) return
  busy.value = true
  error.value = ''
  try {
    const value = await invitationRevocationApi.get(id)
    if (active) {
      accept(value)
      reason.value = ''
    }
  } catch (cause) {
    if (active) {
      const failure = requestFailure(cause)
      error.value = failure.message
      if (failure.forbidden) {
        task.value = undefined
        emit('denied')
      }
    }
  } finally {
    if (active) busy.value = false
  }
}
async function proceed() {
  const value = task.value
  if (!value?.canContinue || busy.value || unknown.value) return
  busy.value = true
  error.value = ''
  try {
    const result = await invitationRevocationApi.continue(value.id)
    if (active) {
      accept(result)
      await load()
    }
  } catch (cause) {
    if (active) {
      const failure = writeFailure(cause)
      error.value = failure.message
      unknown.value = true
      if (failure.forbidden) {
        task.value = undefined
        emit('denied')
      }
    }
  } finally {
    if (active) busy.value = false
  }
}
function newOperation() {
  if (busy.value) return
  task.value = undefined
  reason.value = ''
}
onMounted(load)
</script>
<template>
  <VCard title="人工撤销未用邀请码">
    <div class="qsl-space-y-3">
      <p class="qsl-text-sm">账号：{{ account.username }} · 创建身份：{{ account.createdAt }}</p>
      <p class="qsl-text-xs qsl-text-gray-500">
        用于人工核实插件停用期间的账号停用等情况。只操作这项申请对应的账号身份，不会改指当前同名的新账号。
      </p>
      <VAlert
        v-if="error"
        :closable="false"
        type="error"
        title="撤码办理未完成"
        :description="error"
      />
      <RequestState
        :loading="records.loading.value"
        :failure="records.failure.value"
        @retry="load"
      />
      <template v-if="!task && records.data.value">
        <p v-if="unfinished" class="qsl-text-sm">此页有未完成任务，请选择原任务核对并继续办理。</p>
        <FormKit
          v-model="reason"
          type="textarea"
          label="撤销原因 *"
          :delay="0"
          :disabled="busy || !!pending || unfinished"
        />
        <VButton type="danger" :disabled="busy || !!pending || unfinished" @click="create"
          >撤销该账号未用邀请码</VButton
        >
        <VButton v-if="pending" :disabled="busy" @click="submit(pending)">重试原撤码请求</VButton>
      </template>
      <div v-if="task" class="qsl-space-y-2 qsl-text-sm">
        <p>
          <strong>{{ states[task.state] }}</strong
          >{{ task.auditPending ? ' · 审计待完成' : '' }}
        </p>
        <p class="qsl-break-all">任务编号：{{ task.id }}</p>
        <p>处理范围截止：{{ task.cutoff }}</p>
        <p class="qsl-whitespace-pre-wrap">原因：{{ task.reason }}</p>
        <p v-if="task.error">{{ task.error }}</p>
        <p v-if="task.state === 'PENDING'">已保存撤码任务，尚未确认完成。请刷新任务状态。</p>
        <p v-if="task.state === 'ARCHIVED'">已随备份恢复使旧的未用邀请码失效。这条记录仅供查阅。</p>
        <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
          <VButton :disabled="busy" @click="read(task.id)">刷新任务状态</VButton>
          <VButton
            v-if="task.canContinue"
            type="secondary"
            :disabled="busy || unknown"
            @click="proceed"
            >继续原任务</VButton
          >
          <VButton
            v-if="task.state === 'COMPLETED' || task.state === 'ARCHIVED'"
            :disabled="busy"
            @click="newOperation"
            >新建撤码操作</VButton
          >
        </div>
      </div>
      <div class="qsl-flex qsl-items-center qsl-justify-between">
        <strong class="qsl-text-sm">该账号身份的撤码记录</strong
        ><VButton size="sm" :disabled="busy" @click="load">刷新记录</VButton>
      </div>
      <VEmpty
        v-if="records.data.value && !records.data.value.items.length"
        title="暂无撤码记录"
        message="可在上方填写原因发起人工撤码。"
      />
      <ul v-if="records.data.value" class="qsl-divide-y qsl-divide-gray-100">
        <li v-for="item in records.data.value.items" :key="item.id" class="qsl-list-row">
          <div>
            <strong class="qsl-text-sm">{{ states[item.state] }}</strong>
            <p class="qsl-break-all qsl-text-xs qsl-text-gray-500">{{ item.id }}</p>
          </div>
          <VButton size="sm" :disabled="busy || !!pending" @click="read(item.id)"
            >核对原任务</VButton
          >
        </li>
      </ul>
      <ListPagination
        v-if="records.data.value"
        :page="page"
        :size="records.data.value.size"
        :total="records.data.value.total"
        @change="changePage"
      />
    </div>
  </VCard>
</template>
