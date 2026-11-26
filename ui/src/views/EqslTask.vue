<script setup lang="ts">
import { VAlert, VButton, VCard } from '@halo-dev/components'
import { computed, onMounted, onScopeDispose, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { requestFailure, writeFailure, type CallsignInstance, type RequestFailure } from '../api'
import {
  eqslDeliveryApi,
  eqslItemLabels,
  eqslTaskLabels,
  type EqslPage,
  type EqslTask,
  type EqslTaskItem,
} from '../eqsl-delivery-api'
import { useScopedRequest } from '../use-scoped-request'
import { useEqslPreview } from '../use-eqsl-preview'
import { displayInstant, displayQsoTime, displayTimeText } from '../time-display'
import { useTimeDisplay } from '../use-time-display'
import ImagePreview from '../components/ImagePreview.vue'
import RequestState from '../components/RequestState.vue'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const taskId = computed(() => (typeof route.params.taskId === 'string' ? route.params.taskId : ''))
const task = useScopedRequest<EqslTask>()
const isBuild = computed(() => task.data.value?.kind === 'BUILD')
const items = useScopedRequest<EqslPage<EqslTaskItem>>()
function itemLabel(item: EqslTaskItem) {
  if (item.state === 'GENERATED' && isBuild.value) return '已制卡'
  if (item.state === 'WAITING' && task.data.value?.kind === 'SEND') return '待发送'
  return eqslItemLabels[item.state]
}
const preview = useEqslPreview()
const { timeZone } = useTimeDisplay()
const selectedNumber = ref<number>()
const selected = computed(() =>
  items.data.value?.items.find((item) => item.number === selectedNumber.value),
)
const reviewed = ref(false)
const busy = ref(false)
const needsReload = ref(false)
const error = ref('')
const pollingFailure = ref<RequestFailure>()
let timer: ReturnType<typeof setTimeout> | undefined
let revision = 0
let disposed = false
const canRead = computed(
  () =>
    props.instance.permissions.p03Operate ||
    props.instance.permissions.p03Manage ||
    props.instance.permissions.canContinueCards ||
    props.instance.permissions.canManageExistingCards,
)
const blockedAction = computed(
  () =>
    busy.value ||
    task.loading.value ||
    items.loading.value ||
    needsReload.value ||
    Boolean(pollingFailure.value) ||
    !canRead.value,
)

function cancelPoll() {
  revision++
  if (timer) clearTimeout(timer)
  timer = undefined
}
function schedulePoll() {
  if (disposed || task.data.value?.state !== 'RUNNING' || !canRead.value || busy.value) return
  const current = revision
  timer = setTimeout(() => {
    void poll(current)
  }, 3000)
}
async function poll(current: number) {
  try {
    const [nextTask, nextItems] = await Promise.all([
      eqslDeliveryApi.task(props.instance.callsignId, taskId.value),
      eqslDeliveryApi.items(props.instance.callsignId, taskId.value),
    ])
    if (current !== revision) return
    task.data.value = nextTask
    items.data.value = nextItems
    pollingFailure.value = undefined
    schedulePoll()
  } catch (cause) {
    if (current !== revision) return
    pollingFailure.value = requestFailure(cause)
    if (pollingFailure.value.forbidden) {
      task.clear()
      items.clear()
      preview.clear()
      emit('access-denied', pollingFailure.value)
    }
  }
}
async function load() {
  if (!canRead.value || busy.value) return
  cancelPoll()
  pollingFailure.value = undefined
  await Promise.all([
    task.run(() => eqslDeliveryApi.task(props.instance.callsignId, taskId.value)),
    items.run(() => eqslDeliveryApi.items(props.instance.callsignId, taskId.value)),
  ])
  if (task.data.value && items.data.value) {
    needsReload.value = false
    schedulePoll()
  }
}
onMounted(load)
onScopeDispose(() => {
  disposed = true
  cancelPoll()
})
watch([task.failure, items.failure, preview.failure], (failures) => {
  for (const failure of failures)
    if (failure?.forbidden) {
      preview.clear()
      emit('access-denied', failure)
    }
})
watch(
  [() => props.instance.callsignId, taskId, canRead],
  () => {
    cancelPoll()
    preview.clear()
    task.clear()
    items.clear()
    selectedNumber.value = undefined
  },
  { flush: 'sync' },
)
function select(item: EqslTaskItem) {
  preview.clear()
  selectedNumber.value = item.number
  if (!item.image) renderPreview()
}
function renderPreview() {
  if (!selected.value || !canRead.value) return
  const number = selected.value.number
  preview.schedule((signal) =>
    eqslDeliveryApi.preview(props.instance.callsignId, taskId.value, number, signal),
  )
}
async function act(action: 'confirm' | 'continue' | 'pause' | 'retry-audit') {
  const current = task.data.value
  if (!current || blockedAction.value) return
  if (action === 'retry-audit' && !props.instance.permissions.p03AuditRecovery) return
  if (
    (action === 'confirm' && (!current.canConfirm || !reviewed.value)) ||
    (action === 'continue' && !current.canContinue) ||
    (action === 'pause' && !current.canPause)
  )
    return
  cancelPoll()
  const currentRevision = revision
  busy.value = true
  error.value = ''
  try {
    const result = await eqslDeliveryApi.taskAction(
      props.instance.callsignId,
      current.taskId,
      action,
      { version: current.version, businessRevision: current.businessRevision },
    )
    if (currentRevision !== revision || disposed) return
    task.data.value = result
    reviewed.value = false
    await items.run(() => eqslDeliveryApi.items(props.instance.callsignId, taskId.value))
  } catch (cause) {
    const failure = writeFailure(cause)
    error.value = failure.message
    needsReload.value = true
    if (failure.forbidden) {
      preview.clear()
      emit('access-denied', failure)
    }
  } finally {
    busy.value = false
    if (!needsReload.value) schedulePoll()
  }
}
</script>
<template>
  <div class="qsl-space-y-4">
    <VAlert v-if="!canRead" :closable="false" type="info" title="当前无任务访问权限" />
    <RequestState
      :loading="task.loading.value || items.loading.value"
      :failure="task.failure.value || items.failure.value || pollingFailure"
      @retry="load"
    />
    <VAlert v-if="error" :closable="false" type="error" title="操作尚未完成" :description="error" />
    <VAlert
      v-if="needsReload || pollingFailure"
      :closable="false"
      type="warning"
      title="请重新读取任务核对当前状态"
      description="当前页面可能不是最新状态；不会自动重复发送。"
    />
    <template v-if="task.data.value && canRead">
      <VCard :title="`${isBuild ? '制卡' : '发卡'}任务 · ${eqslTaskLabels[task.data.value.state]}`">
        <div class="qsl-space-y-3">
          <p class="qsl-text-sm">
            {{ task.data.value.createdBy }} 建立 ·
            {{ displayTimeText(displayInstant(task.data.value.createdAt, timeZone))
            }}<span v-if="task.data.value.runner"> · 执行身份：{{ task.data.value.runner }}</span>
          </p>
          <p v-if="isBuild" class="qsl-text-sm">
            共 {{ task.data.value.counts.total }} 项 · 待制卡 {{ task.data.value.counts.waiting }} ·
            已制卡 {{ task.data.value.counts.generated }} · 跳过
            {{ task.data.value.counts.skipped }}
          </p>
          <p v-else class="qsl-text-sm">
            共 {{ task.data.value.counts.total }} 项 · 待发送
            {{ task.data.value.counts.waiting + task.data.value.counts.generated }} · 发送中
            {{ task.data.value.counts.sending }} · SMTP 已接受
            {{ task.data.value.counts.accepted }} · 失败 {{ task.data.value.counts.failed }} · 未知
            {{ task.data.value.counts.unknown }} · 跳过 {{ task.data.value.counts.skipped }}
          </p>
          <VAlert
            v-if="task.data.value.reason"
            :closable="false"
            type="warning"
            :title="task.data.value.reason"
          />
          <VAlert
            v-if="task.data.value.auditPending"
            :closable="false"
            type="warning"
            title="审计待补记"
          />
          <p v-if="isBuild" class="qsl-text-xs qsl-text-gray-500">
            卡图保存为 Halo 公开附件。通联变更或已有有效电子卡的项目会跳过。
          </p>
          <p v-else class="qsl-text-xs qsl-text-gray-500">
            原卡图随邮件发送，每卡一封。单封失败或结果未知会继续其他项。配置或权限问题会暂停任务。
          </p>
          <FormKit
            v-if="task.data.value.canConfirm"
            v-model="reviewed"
            type="checkbox"
            :label="isBuild ? '已核对通联与卡图，确认生成公开附件' : '已核对收件人、邮件文字与卡图'"
            :disabled="blockedAction"
          />
          <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
            <VButton
              v-if="task.data.value.canConfirm"
              type="secondary"
              :disabled="blockedAction || !reviewed || !items.data.value"
              :loading="busy"
              @click="act('confirm')"
              >{{ isBuild ? '确认并开始制卡' : '确认并发送' }} {{ task.data.value.counts.total }}
              {{ isBuild ? '张' : '封' }}</VButton
            >
            <VButton
              v-if="task.data.value.canContinue"
              type="secondary"
              :disabled="blockedAction"
              :loading="busy"
              @click="act('continue')"
              >继续未完成项</VButton
            >
            <VButton v-if="task.data.value.canPause" :disabled="blockedAction" @click="act('pause')"
              >暂停任务</VButton
            >
            <VButton
              v-if="task.data.value.auditPending && instance.permissions.p03AuditRecovery"
              :disabled="blockedAction"
              @click="act('retry-audit')"
              >重试审计</VButton
            >
            <VButton :disabled="busy" @click="load">重新读取</VButton>
            <VButton
              :route="{
                name: isBuild ? 'QslEqslBuild' : 'QslEqslSend',
                query: { callsignId: instance.callsignId },
              }"
              >{{ isBuild ? '返回制卡' : '返回发卡' }}</VButton
            >
            <VButton
              v-if="isBuild && task.data.value.counts.generated"
              :route="{ name: 'QslEqslSend', query: { callsignId: instance.callsignId } }"
              >去发卡</VButton
            >
          </div>
        </div>
      </VCard>
      <VCard title="逐项核对与处理结果">
        <ul v-if="items.data.value" class="qsl-divide-y qsl-divide-gray-100">
          <li
            v-for="item in items.data.value.items"
            :key="item.number"
            class="qsl-space-y-2 qsl-py-3"
          >
            <div class="qsl-flex qsl-flex-wrap qsl-items-center qsl-justify-between qsl-gap-2">
              <div class="qsl-min-w-0 qsl-text-sm">
                <strong
                  >{{ item.number }}. {{ item.qso.stationCallsign || '未知' }} →
                  {{ item.qso.call || '未知' }}</strong
                >
                <p>
                  {{ displayTimeText(displayQsoTime(item.qso.qsoDate, item.qso.timeOn, timeZone)) }}
                  · {{ itemLabel(item) }}
                </p>
                <p v-if="item.recipientAddress" class="qsl-break-words">
                  {{ item.recipientAddress }}
                </p>
              </div>
              <div class="qsl-flex qsl-gap-2">
                <VButton size="sm" @click="select(item)">核对内容</VButton
                ><VButton
                  v-if="item.cardId"
                  size="sm"
                  :route="{
                    name: 'QslEqslCardDetail',
                    params: { cardId: item.cardId },
                    query: { callsignId: instance.callsignId },
                  }"
                  >查看卡片</VButton
                >
              </div>
            </div>
            <p v-if="item.reason" class="qsl-break-words qsl-text-sm qsl-text-amber-700">
              {{ item.reason }}
            </p>
            <div
              v-if="selectedNumber === item.number"
              class="qsl-space-y-3 qsl-rounded qsl-border qsl-border-gray-100 qsl-p-3"
            >
              <p class="qsl-text-xs qsl-text-gray-500">
                卡图：{{ item.imageTemplateName
                }}<span v-if="item.mailTemplateName"> · 邮件：{{ item.mailTemplateName }}</span>
              </p>
              <VAlert
                v-if="item.missingFields.length"
                :closable="false"
                type="warning"
                title="通联变量缺项"
                :description="item.missingFields.join('、')"
              />
              <template v-if="!isBuild">
                <p class="qsl-break-words qsl-font-medium">{{ item.subject }}</p>
                <p class="qsl-whitespace-pre-wrap qsl-break-words qsl-text-sm">
                  {{ item.body || '（正文为空）' }}
                </p>
              </template>
              <ImagePreview v-if="item.image" :image="item.image" alt="本次电子卡图片" />
              <template v-else
                ><RequestState
                  :loading="preview.loading.value || preview.updating.value"
                  :failure="preview.failure.value"
                  @retry="renderPreview" /><ImagePreview
                  v-if="preview.url.value"
                  :image="{ url: preview.url.value, unavailableReason: null }"
                  alt="待确认电子卡预览"
              /></template>
            </div>
          </li>
        </ul>
      </VCard>
    </template>
  </div>
</template>
