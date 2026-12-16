<script setup lang="ts">
import { Dialog, VAlert, VButton, VCard, VEmpty, VModal } from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import { writeFailure, type RequestFailure } from '../api'
import type { Page } from '../card-api'
import {
  paperMailApi,
  paperMailCanSend,
  paperMailCanSkip,
  paperMailSceneLabels,
  paperMailStateLabels,
  type PaperMailNotice,
  type PaperMailBatchResult,
} from '../paper-mail-api'
import { useScopedRequest } from '../use-scoped-request'
import { displayInstant, displayTimeText } from '../time-display'
import { useTimeDisplay } from '../use-time-display'
import ListPagination from './ListPagination.vue'
import ListCardHeader from './ListCardHeader.vue'
import RequestState from './RequestState.vue'

const props = defineProps<{
  callsignId: string
  sourceId?: string
  refreshToken?: number | string
  disabled?: boolean
}>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const records = useScopedRequest<Page<PaperMailNotice>>()
const page = ref(1)
const selected = ref<string[]>([])
const detail = ref<PaperMailNotice>()
const busy = ref(false)
const error = ref('')
const result = ref<PaperMailBatchResult>()
const needsReload = ref(false)
const { timeZone } = useTimeDisplay()
const disabled = computed(
  () => !!props.disabled || busy.value || records.loading.value || needsReload.value,
)
const selectable = computed(
  () => records.data.value?.items.filter(paperMailCanSend).map((item) => item.id) ?? [],
)
const selectedIds = computed(() => selected.value.filter((id) => selectable.value.includes(id)))
const allSelected = computed(
  () => selectable.value.length > 0 && selectedIds.value.length === selectable.value.length,
)
const dateText = (value: string) => displayTimeText(displayInstant(value, timeZone.value))
async function load() {
  const value = await records.run(() =>
    paperMailApi.list(props.callsignId, page.value, props.sourceId),
  )
  if (value) {
    needsReload.value = false
    selected.value = selected.value.filter((id) =>
      value.items.some((item) => item.id === id && paperMailCanSend(item)),
    )
    if (detail.value) detail.value = value.items.find((item) => item.id === detail.value?.id)
  }
}
watch(
  [() => props.callsignId, () => props.sourceId],
  () => {
    page.value = 1
    selected.value = []
    detail.value = undefined
    result.value = undefined
    error.value = ''
    records.clear()
    void load()
  },
  { immediate: true },
)
watch([page, () => props.refreshToken], load)
watch(records.failure, (failure) => {
  if (failure?.forbidden) emit('access-denied', failure)
})
function selectAll(event: Event) {
  selected.value = (event.target as HTMLInputElement).checked ? [...selectable.value] : []
}
function recover() {
  const sourceId = props.sourceId
  if (sourceId) return perform(() => paperMailApi.recover(props.callsignId, sourceId))
}
async function perform(action: () => Promise<unknown>) {
  if (disabled.value) return
  busy.value = true
  error.value = ''
  const scope = props.callsignId
  try {
    await action()
    if (scope === props.callsignId) await load()
  } catch (cause) {
    const failure = writeFailure(cause)
    if (scope === props.callsignId) {
      error.value = failure.message
      needsReload.value = true
      if (failure.forbidden) emit('access-denied', failure)
    }
  } finally {
    busy.value = false
  }
}
function send(notice: PaperMailNotice) {
  if (disabled.value || !paperMailCanSend(notice)) return
  const scope = props.callsignId
  Dialog.warning({
    title: '发送此封纸卡邮件？',
    description: `收件邮箱：${notice.email}。发送失败或结果未知均不重发，请先核对邮件内容。`,
    confirmText: '确认发送',
    cancelText: '取消',
    showCancel: true,
    onConfirm: () => {
      if (scope !== props.callsignId) return
      return perform(() => paperMailApi.send(scope, notice.id, notice.version))
    },
  })
}
function skip(notice: PaperMailNotice) {
  if (disabled.value || !paperMailCanSkip(notice)) return
  const scope = props.callsignId
  Dialog.warning({
    title: '跳过此封通知？',
    description: '跳过后不再发送，业务记录和通知记录继续保留。',
    confirmText: '确认跳过',
    cancelText: '取消',
    showCancel: true,
    onConfirm: () => {
      if (scope !== props.callsignId) return
      return perform(() => paperMailApi.skip(scope, notice.id, notice.version))
    },
  })
}
function batchSend() {
  if (disabled.value || !selectedIds.value.length) return
  const ids = [...selectedIds.value]
  const scope = props.callsignId
  Dialog.warning({
    title: `发送所选 ${ids.length} 封纸卡邮件？`,
    description: '按已保存的收件邮箱和邮件内容逐封提交。失败和结果未知均不重发。',
    confirmText: '确认批量发送',
    cancelText: '取消',
    showCancel: true,
    onConfirm: () => {
      if (scope !== props.callsignId) return
      return perform(async () => {
        const value = await paperMailApi.batchSend(scope, ids)
        if (scope === props.callsignId) {
          result.value = value
          selected.value = []
        }
      })
    },
  })
}
</script>

<template>
  <VCard :body-class="['!qsl-p-0']">
    <template #header>
      <ListCardHeader title="纸卡邮件记录">
        <div class="qsl-list-toolbar">
          <VButton :disabled="disabled || !selectedIds.length" @click="batchSend"
            >发送所选 {{ selectedIds.length }} 封</VButton
          >
          <VButton :disabled="busy || records.loading.value || props.disabled" @click="load"
            >刷新记录</VButton
          >
          <VButton v-if="sourceId" :disabled="disabled" @click="recover">补全通知记录</VButton>
        </div>
      </ListCardHeader>
    </template>
    <div class="qsl-space-y-3 qsl-p-4">
      <p class="qsl-text-xs qsl-text-gray-500">
        “SMTP服务器已接受”仅表示邮件已被SMTP服务器接受，不代表最终送达。失败和结果未知均不重发；邮件结果不改变制卡、投递或收卡事实。
      </p>
      <p v-if="sourceId" class="qsl-text-xs qsl-text-gray-500">
        业务已保存但通知记录缺失时，可“补全通知记录”；此操作不会补发历史业务或重发已有邮件。
      </p>
      <VAlert
        v-if="error"
        type="error"
        :closable="false"
        title="请核对邮件操作结果"
        :description="error"
      />
      <VAlert
        v-if="needsReload"
        type="warning"
        :closable="false"
        title="请先刷新记录核对实际结果"
      />
      <div v-if="result" class="qsl-text-sm" role="status">
        SMTP服务器已接受 {{ result.submitted }} 封，跳过 {{ result.skipped }} 封，失败
        {{ result.failed }} 封。
        <p
          v-for="item in result.items.filter((item) => item.error)"
          :key="item.id"
          class="qsl-text-red-600"
        >
          {{ item.id }}：{{ item.error }}
        </p>
      </div>
      <RequestState
        :loading="records.loading.value"
        :failure="records.failure.value"
        @retry="load"
      />
      <VEmpty
        v-if="records.data.value && !records.data.value.items.length"
        title="暂无纸卡邮件记录"
        message="完成相应业务且已确认通知邮箱后，按场景策略生成记录；未填写邮箱时不生成邮件。"
      />
    </div>
    <div v-if="records.data.value?.items.length" class="qsl-table-scroll">
      <table class="qsl-data-table qsl-min-w-[760px]">
        <thead>
          <tr>
            <th>
              <input
                type="checkbox"
                aria-label="选择本页可发送的邮件"
                :checked="allSelected"
                :disabled="disabled || !selectable.length"
                @change="selectAll"
              />
            </th>
            <th>场景 / 时间</th>
            <th>对方呼号 / 邮箱</th>
            <th>提交结果</th>
            <th>操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="notice in records.data.value.items" :key="notice.id">
            <td>
              <input
                v-model="selected"
                type="checkbox"
                :value="notice.id"
                :aria-label="`选择 ${notice.recipientCallsign} 的邮件`"
                :disabled="disabled || !paperMailCanSend(notice)"
              />
            </td>
            <td>
              {{ paperMailSceneLabels[notice.scene] }}<span v-if="notice.test">（测试）</span>
              <p class="qsl-text-xs qsl-text-gray-500">{{ dateText(notice.occurredAt) }}</p>
            </td>
            <td>
              {{ notice.senderCallsign }} → {{ notice.recipientCallsign }}
              <p class="qsl-break-all qsl-text-xs">{{ notice.email }}</p>
            </td>
            <td>
              {{ paperMailStateLabels[notice.state] }}
              <p v-if="notice.failure" class="qsl-text-xs qsl-text-red-600">{{ notice.failure }}</p>
              <p v-if="notice.auditPending" class="qsl-text-amber-700">审计待补记</p>
            </td>
            <td>
              <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
                <VButton size="sm" :disabled="busy" @click="detail = notice">查看邮件</VButton>
                <VButton
                  v-if="paperMailCanSend(notice)"
                  size="sm"
                  type="secondary"
                  :disabled="disabled"
                  @click="send(notice)"
                  >发送</VButton
                >
                <VButton
                  v-if="paperMailCanSkip(notice)"
                  size="sm"
                  :disabled="disabled"
                  @click="skip(notice)"
                  >跳过</VButton
                >
                <VButton
                  v-if="notice.auditPending"
                  size="sm"
                  :disabled="disabled"
                  @click="perform(() => paperMailApi.retryAudit(callsignId, notice.id))"
                  >补记审计</VButton
                >
              </div>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
    <template v-if="records.data.value" #footer
      ><ListPagination
        :page="page"
        :size="records.data.value.size"
        :total="records.data.value.total"
        :disabled="busy || props.disabled"
        @change="page = $event"
    /></template>
  </VCard>
  <VModal
    v-if="detail"
    title="纸卡邮件内容"
    :width="680"
    :mount-to-body="true"
    @close="detail = undefined"
  >
    <div class="qsl-space-y-3 qsl-break-words">
      <p>收件邮箱：{{ detail.email }}</p>
      <p>{{ paperMailStateLabels[detail.state] }}</p>
      <p class="qsl-font-semibold">{{ detail.subject }}</p>
      <p class="qsl-whitespace-pre-wrap qsl-text-sm">{{ detail.body }}</p>
      <p v-if="detail.failure" class="qsl-text-red-600">{{ detail.failure }}</p>
    </div>
    <template #footer><VButton @click="detail = undefined">关闭</VButton></template>
  </VModal>
</template>
