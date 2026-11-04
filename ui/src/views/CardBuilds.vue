<script setup lang="ts">
import { Dialog, Toast, VAlert, VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, onUnmounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { requestFailure, type CallsignInstance, type RequestFailure } from '../api'
import { cardBuildApi, type CardBuildTask } from '../card-build-api'
import ImagePreview from '../components/ImagePreview.vue'
import ListPagination from '../components/ListPagination.vue'
import RequestState from '../components/RequestState.vue'
import { displayInstant, displayQsoTime, displayTimeText } from '../time-display'
import { useScopedRequest } from '../use-scoped-request'
import { useTimeDisplay } from '../use-time-display'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const router = useRouter()
const { timeZone } = useTimeDisplay()
const taskId = computed(() => (typeof route.params.taskId === 'string' ? route.params.taskId : ''))
const page = ref(1)
const busy = ref(false)
const error = ref('')
const listRequest = useScopedRequest<Awaited<ReturnType<typeof cardBuildApi.list>>>()
const detailRequest = useScopedRequest<{
  task: CardBuildTask
  items: Awaited<ReturnType<typeof cardBuildApi.items>>
}>()
const list = listRequest.data
const loadingList = listRequest.loading
const listFailure = listRequest.failure
const detail = detailRequest.data
const loadingDetail = detailRequest.loading
const detailFailure = detailRequest.failure
const task = computed(() => detail.value?.task)
const currentStock = computed(() => task.value?.currentStock)
const canWrite = computed(() => props.instance.permissions.p03Operate && !props.instance.blocked)
const canStart = computed(
  () =>
    canWrite.value &&
    !busy.value &&
    (!!currentStock.value || task.value?.state === 'PAUSED') &&
    ['DRAFT', 'PAUSED'].includes(task.value?.state ?? ''),
)
let timer: ReturnType<typeof setTimeout> | undefined
let active = true

function stateLabel(state: CardBuildTask['state']) {
  return { DRAFT: '待核对', RUNNING: '正在建卡', PAUSED: '已暂停', COMPLETED: '已完成' }[state]
}

function stopPolling() {
  if (timer) clearTimeout(timer)
  timer = undefined
}

async function load() {
  stopPolling()
  const callsignId = props.instance.callsignId
  const id = taskId.value
  if (!id) {
    await listRequest.run(() => cardBuildApi.list(callsignId, page.value))
    return
  }
  const result = await detailRequest.run(async () => {
    const loaded = await cardBuildApi.get(callsignId, id)
    const items = await cardBuildApi.items(callsignId, id, page.value)
    return { task: loaded, items }
  })
  if (active && result?.task.state === 'RUNNING') timer = setTimeout(() => void load(), 3000)
}

watch(
  () => [props.instance.callsignId, taskId.value],
  () => {
    stopPolling()
    listRequest.clear()
    detailRequest.clear()
    error.value = ''
    if (page.value !== 1) page.value = 1
    else void load()
  },
  { immediate: true },
)
watch(page, () => void load())
watch([listFailure, detailFailure], (failures) => {
  for (const failure of failures) if (failure?.forbidden) emit('access-denied', failure)
})
onUnmounted(() => {
  active = false
  stopPolling()
})

function openTask(id: string) {
  void router.push({
    name: 'QslCardBuildDetail',
    params: { taskId: id },
    query: { callsignId: props.instance.callsignId },
  })
}

function start() {
  if (!canStart.value || !task.value) return
  const current = task.value
  const stock = currentStock.value
  const callsignId = props.instance.callsignId
  Dialog.warning({
    title: current.state === 'DRAFT' ? '确认批量创建卡片？' : '使用当前卡款和批次继续？',
    description: stock
      ? `卡款「${stock.design.name}」，每卡容量 ${stock.design.qsoCapacity} 条；批次「${stock.batch.name}」当前可用 ${stock.batch.available} 张。请核对页面图片与逐卡计划。确认后后台执行，已成功卡片保持不变。`
      : '当前库存资料不可读。本次仅尝试认回已保存卡片的处理结果；仍需新建卡片时任务保持暂停，须先恢复库存资料并重新核对。',
    confirmText: current.state === 'DRAFT' ? '确认建卡' : '核对无误，继续',
    cancelText: '取消',
    showCancel: true,
    onConfirm: async () => {
      if (!active || callsignId !== props.instance.callsignId || current.id !== taskId.value) return
      busy.value = true
      error.value = ''
      try {
        const input = {
          version: current.version,
          designVersion: stock?.design.version ?? null,
          batchVersion: stock?.batch.version ?? null,
        }
        if (current.state === 'DRAFT') await cardBuildApi.confirm(callsignId, current.id, input)
        else await cardBuildApi.continueTask(callsignId, current.id, input)
        if (!active || callsignId !== props.instance.callsignId) return
        Toast.success('操作已提交，请查看任务状态与逐卡结果。')
        await load()
      } catch (cause) {
        if (!active || callsignId !== props.instance.callsignId) return
        const failure = requestFailure(cause)
        error.value = failure.message
        if (failure.forbidden) emit('access-denied', failure)
      } finally {
        if (active) busy.value = false
      }
    },
  })
}

async function retryCompletedAudit() {
  const current = task.value
  const callsignId = props.instance.callsignId
  if (
    !current ||
    current.state !== 'COMPLETED' ||
    !current.auditPending ||
    !canWrite.value ||
    busy.value
  )
    return
  busy.value = true
  error.value = ''
  try {
    await cardBuildApi.continueTask(callsignId, current.id, {
      version: current.version,
      designVersion: null,
      batchVersion: null,
    })
    if (active && callsignId === props.instance.callsignId) await load()
  } catch (cause) {
    if (active && callsignId === props.instance.callsignId)
      error.value = requestFailure(cause).message
  } finally {
    if (active) busy.value = false
  }
}
</script>

<template>
  <div class="qsl-space-y-4">
    <div class="qsl-flex qsl-flex-wrap qsl-items-center qsl-justify-between qsl-gap-3">
      <h2 class="qsl-text-lg qsl-font-semibold">
        {{ taskId ? '批量建卡核对与结果' : '批量建卡任务' }}
      </h2>
      <div class="qsl-flex qsl-flex-wrap qsl-justify-end qsl-gap-2">
        <VButton
          v-if="taskId"
          @click="
            router.push({ name: 'QslCardBuilds', query: { callsignId: instance.callsignId } })
          "
          >返回任务列表</VButton
        >
        <VButton
          v-if="canWrite"
          @click="
            router.push({ name: 'QslQsoRecords', query: { callsignId: instance.callsignId } })
          "
          >选择通联发起新任务</VButton
        >
        <VButton :disabled="busy || loadingList || loadingDetail" @click="load">刷新</VButton>
      </div>
    </div>
    <VAlert v-if="error" type="error" :closable="false" :description="error" />
    <template v-if="!taskId">
      <RequestState :loading="loadingList" :failure="listFailure" @retry="load" />
      <VCard v-if="list">
        <VEmpty
          v-if="!list.items.length"
          title="暂无批量建卡任务"
          message="在通联记录中选择范围并预览，核对后再开始建卡。"
        />
        <div v-else class="qsl-overflow-x-auto">
          <table class="qsl-w-full qsl-min-w-[760px] qsl-border-collapse qsl-text-left qsl-text-xs">
            <thead class="qsl-border-b qsl-border-gray-100 qsl-bg-gray-50 qsl-text-gray-500">
              <tr>
                <th scope="col" class="qsl-px-4 qsl-py-3 qsl-font-medium">创建时间</th>
                <th scope="col" class="qsl-px-4 qsl-py-3 qsl-font-medium">卡款 / 批次</th>
                <th scope="col" class="qsl-px-4 qsl-py-3 qsl-font-medium">状态</th>
                <th scope="col" class="qsl-px-4 qsl-py-3 qsl-font-medium">计划卡数</th>
                <th scope="col" class="qsl-px-4 qsl-py-3 qsl-font-medium">已创建 / 跳过项</th>
                <th scope="col" class="qsl-px-4 qsl-py-3 qsl-font-medium">发起人</th>
                <th scope="col" class="qsl-px-4 qsl-py-3 qsl-font-medium"></th>
              </tr>
            </thead>
            <tbody class="qsl-divide-y qsl-divide-gray-100 qsl-text-gray-700">
              <tr v-for="item in list.items" :key="item.id">
                <td class="qsl-px-4 qsl-py-3 qsl-align-top">
                  {{ displayTimeText(displayInstant(item.createdAt, timeZone)) }}
                </td>
                <td class="qsl-px-4 qsl-py-3 qsl-align-top">
                  {{ item.stock.design.name }} / {{ item.stock.batch.name }}
                </td>
                <td class="qsl-px-4 qsl-py-3 qsl-align-top">{{ stateLabel(item.state) }}</td>
                <td class="qsl-px-4 qsl-py-3 qsl-align-top">{{ item.totalCards }}</td>
                <td class="qsl-px-4 qsl-py-3 qsl-align-top">
                  {{ item.counts.CREATED ?? 0 }} / {{ item.counts.SKIPPED ?? 0 }}
                </td>
                <td class="qsl-px-4 qsl-py-3 qsl-align-top">{{ item.createdBy }}</td>
                <td class="qsl-px-4 qsl-py-3 qsl-align-top">
                  <VButton size="xs" @click="openTask(item.id)">查看</VButton>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <ListPagination
          :page="page"
          :size="list.size"
          :total="list.total"
          :disabled="loadingList"
          @change="page = $event"
        />
      </VCard>
    </template>
    <template v-else>
      <RequestState :loading="loadingDetail" :failure="detailFailure" @retry="load" />
      <template v-if="task && detail">
        <VAlert
          :type="task.state === 'PAUSED' ? 'warning' : 'info'"
          :closable="false"
          :title="stateLabel(task.state)"
          :description="
            task.reason ??
            '确认后后台持续执行，关闭页面不停止。进程重启后须人工继续；每张卡保留独立处理结果。'
          "
        />
        <VAlert
          v-if="task.auditPending"
          type="warning"
          :closable="false"
          description="任务审计尚未完成，请重新执行当前确认／继续操作恢复。"
        />
        <VCard title="任务与当前库存">
          <VButton
            v-if="task.state === 'COMPLETED' && task.auditPending && canWrite"
            :disabled="busy"
            :loading="busy"
            @click="retryCompletedAudit"
            >补记任务审计</VButton
          >
          <div class="qsl-grid qsl-gap-4 md:qsl-grid-cols-2">
            <div class="qsl-space-y-2 qsl-text-sm">
              <p>选择 {{ task.totalQsos }} 条 QSO，计划创建 {{ task.totalCards }} 张卡。</p>
              <p>
                已创建 {{ task.counts.CREATED ?? 0 }} 张 · 待处理 {{ task.counts.READY ?? 0 }} 项 ·
                跳过 {{ task.counts.SKIPPED ?? 0 }} 项
              </p>
              <p>发起人：{{ task.createdBy }} · 执行账号：{{ task.runner ?? '待确认' }}</p>
              <p>发起时间：{{ displayTimeText(displayInstant(task.createdAt, timeZone)) }}</p>
              <p>
                原预览：{{ task.stock.design.name }}，容量
                {{ task.stock.design.qsoCapacity }} 条；{{ task.stock.batch.name }}，可用
                {{ task.stock.batch.available }} 张。
              </p>
              <p class="qsl-text-gray-500">
                跳过项可能是预览中排除的单条 QSO 或执行中跳过的整张计划卡，请逐项查看原因。
              </p>
            </div>
            <div v-if="currentStock" class="qsl-space-y-3 qsl-text-sm">
              <h3 class="qsl-font-medium">当前卡款和批次 · 供尚未创建的卡片核对</h3>
              <ImagePreview :image="currentStock.design.image" :alt="currentStock.design.name" />
              <p>
                {{ currentStock.design.name
                }}{{
                  currentStock.design.designVersion
                    ? `（${currentStock.design.designVersion}）`
                    : ''
                }}
                · 每卡 {{ currentStock.design.qsoCapacity }} 条
              </p>
              <p>
                {{ currentStock.batch.name }} · 可用 {{ currentStock.batch.available }} 张 · 已占用
                {{ currentStock.batch.occupied }} 张
              </p>
              <p
                v-if="!currentStock.design.enabled || !currentStock.batch.enabled"
                class="qsl-text-amber-700"
              >
                当前卡款或批次已禁用。
              </p>
            </div>
          </div>
          <VAlert
            v-if="task.stockIssue"
            class="qsl-mt-3"
            type="warning"
            :closable="false"
            :description="task.stockIssue"
          />
          <div
            v-if="task.state === 'DRAFT' || task.state === 'PAUSED'"
            class="qsl-mt-4 qsl-space-y-3"
          >
            <p class="qsl-text-sm qsl-text-gray-600">
              分组保持原计划。QSO
              已变化时整张跳过；当前容量装不下原组时须重新预览。执行账号须一直有权限。
            </p>
            <VButton type="primary" :disabled="!canStart" :loading="busy" @click="start">{{
              task.state === 'DRAFT' ? '核对后开始建卡' : '核对当前卡款批次后继续'
            }}</VButton>
          </div>
        </VCard>
        <VCard title="逐卡计划与处理结果">
          <div
            v-for="item in detail.items.items"
            :key="item.number"
            class="qsl-border-b qsl-border-gray-100 qsl-py-4 qsl-space-y-2"
          >
            <div class="qsl-flex qsl-flex-wrap qsl-justify-between qsl-gap-2 qsl-text-sm">
              <strong
                >第 {{ item.number }} 项 ·
                {{ { READY: '待建卡', CREATED: '已创建', SKIPPED: '已跳过' }[item.state] }} ·
                {{ item.qsos.length }} 条 QSO</strong
              >
              <VButton
                v-if="item.cardId"
                size="xs"
                @click="
                  router.push({
                    name: 'QslCardDetail',
                    params: { cardId: item.cardId },
                    query: { callsignId: instance.callsignId },
                  })
                "
                >查看卡片</VButton
              >
            </div>
            <p v-if="item.reason" class="qsl-text-sm qsl-text-amber-700">{{ item.reason }}</p>
            <div class="qsl-overflow-x-auto">
              <table
                class="qsl-w-full qsl-min-w-[760px] qsl-border-collapse qsl-text-left qsl-text-xs"
              >
                <thead class="qsl-border-b qsl-border-gray-100 qsl-bg-gray-50 qsl-text-gray-500">
                  <tr>
                    <th scope="col" class="qsl-px-4 qsl-py-3 qsl-font-medium">我方完整呼号</th>
                    <th scope="col" class="qsl-px-4 qsl-py-3 qsl-font-medium">对方完整呼号</th>
                    <th scope="col" class="qsl-px-4 qsl-py-3 qsl-font-medium">通联时间</th>
                    <th scope="col" class="qsl-px-4 qsl-py-3 qsl-font-medium">模式 / 波段</th>
                    <th scope="col" class="qsl-px-4 qsl-py-3 qsl-font-medium"></th>
                  </tr>
                </thead>
                <tbody class="qsl-divide-y qsl-divide-gray-100 qsl-text-gray-700">
                  <tr v-for="qso in item.qsos" :key="qso.qsoId">
                    <td class="qsl-px-4 qsl-py-3 qsl-align-top">
                      {{ qso.stationCallsign || '未填写' }}
                    </td>
                    <td class="qsl-px-4 qsl-py-3 qsl-align-top">{{ qso.call || '未填写' }}</td>
                    <td class="qsl-px-4 qsl-py-3 qsl-align-top">
                      {{ displayTimeText(displayQsoTime(qso.qsoDate, qso.timeOn, timeZone)) }}
                    </td>
                    <td class="qsl-px-4 qsl-py-3 qsl-align-top">
                      {{ qso.mode || '未填写' }} / {{ qso.band || '未填写' }}
                    </td>
                    <td class="qsl-px-4 qsl-py-3 qsl-align-top">
                      <VButton
                        size="xs"
                        @click="
                          router.push({
                            name: 'QslQsoDetail',
                            params: { qsoId: qso.qsoId },
                            query: { callsignId: instance.callsignId },
                          })
                        "
                        >查看原通联</VButton
                      >
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
          </div>
          <ListPagination
            :page="page"
            :size="detail.items.size"
            :total="detail.items.total"
            :disabled="busy || loadingDetail"
            @change="page = $event"
          />
        </VCard>
      </template>
    </template>
  </div>
</template>
