<script setup lang="ts">
import TableSortHeader from '../components/TableSortHeader.vue'
import { sortRowsBy, type OrderDirection } from '../table-order'
import { Dialog, Toast, VAlert, VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, onUnmounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { requestFailure, type CallsignInstance, type RequestFailure } from '../api'
import { cardBuildApi, type CardBuildTask } from '../card-build-api'
import { cardUsageLabel } from '../card-design-usages'
import ImagePreview from '../components/ImagePreview.vue'
import ListCardHeader from '../components/ListCardHeader.vue'
import ListFilterBar from '../components/ListFilterBar.vue'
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
const order = ref<OrderDirection>('DESC')
const callOrder = ref<OrderDirection>()
function sortRows(next: OrderDirection) {
  order.value = next
  if (page.value !== 1) page.value = 1
  else void load()
}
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
    await listRequest.run(() => cardBuildApi.list(callsignId, page.value, 20, order.value))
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
    title: current.state === 'DRAFT' ? '确认批量创建卡片？' : '使用当前卡款继续？',
    description: stock
      ? `卡款「${stock.design.name}」，每卡容量 ${stock.design.qsoCapacity} 条；当前可用 ${stock.inventory.available} 张（申请预占 ${stock.inventory.reserved} 张）。请核对页面图片与逐卡计划。确认后后台执行，已成功卡片保持不变。`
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
    <div
      v-if="taskId"
      class="qsl-flex qsl-flex-wrap qsl-items-center qsl-justify-between qsl-gap-3"
    >
      <h2 class="qsl-text-lg qsl-font-semibold">批量建卡核对与结果</h2>
      <div class="qsl-flex qsl-flex-wrap qsl-justify-end qsl-gap-2">
        <VButton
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
    <VCard v-if="!taskId" :body-class="['!qsl-p-0']">
      <template #header>
        <ListCardHeader title="批量建卡任务">
          <VButton
            v-if="canWrite"
            :route="{ name: 'QslQsoRecords', query: { callsignId: instance.callsignId } }"
            >选择通联发起新任务</VButton
          >
        </ListCardHeader>
      </template>
      <ListFilterBar>
        <template #actions>
          <VButton :disabled="busy || loadingList || loadingDetail" @click="load">刷新</VButton>
        </template>
      </ListFilterBar>
      <RequestState :loading="loadingList" :failure="listFailure" @retry="load" />
      <template v-if="list">
        <VEmpty
          v-if="!list.items.length"
          title="暂无批量建卡任务"
          message="在通联记录中选择范围并预览，核对后再开始建卡。"
        />
        <div v-else class="qsl-table-scroll">
          <table class="qsl-data-table qsl-min-w-[760px]">
            <thead>
              <tr>
                <TableSortHeader label="创建时间" :direction="order" @sort="sortRows" />
                <th scope="col">卡款</th>
                <th scope="col">状态</th>
                <th scope="col">计划卡数</th>
                <th scope="col">已创建 / 跳过项</th>
                <th scope="col">发起人</th>
                <th scope="col"></th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="item in list.items" :key="item.id">
                <td>
                  {{ displayTimeText(displayInstant(item.createdAt, timeZone)) }}
                </td>
                <td>{{ item.stock.design.name }}</td>
                <td>{{ stateLabel(item.state) }}</td>
                <td>{{ item.totalCards }}</td>
                <td>{{ item.counts.CREATED ?? 0 }} / {{ item.counts.SKIPPED ?? 0 }}</td>
                <td>{{ item.createdBy }}</td>
                <td>
                  <VButton size="xs" @click="openTask(item.id)">查看</VButton>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </template>
      <template v-if="list" #footer>
        <ListPagination
          :page="page"
          :size="list.size"
          :total="list.total"
          :disabled="loadingList"
          @change="page = $event"
        />
      </template>
    </VCard>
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
                原预览：{{ task.stock.design.name }} ·
                {{ cardUsageLabel(task.stock.design.usages) }}，容量
                {{ task.stock.design.qsoCapacity }} 条；可用
                {{ task.stock.inventory.available }} 张，申请预占
                {{ task.stock.inventory.reserved }} 张。
              </p>
              <p class="qsl-text-gray-500">
                跳过项可能是预览中排除的单条 QSO 或执行中跳过的整张计划卡，请逐项查看原因。
              </p>
            </div>
            <div v-if="currentStock" class="qsl-space-y-3 qsl-text-sm">
              <h3 class="qsl-font-medium">当前卡款 · 供尚未创建的卡片核对</h3>
              <ImagePreview :image="currentStock.design.image" :alt="currentStock.design.name" />
              <p>
                {{ currentStock.design.name
                }}{{
                  currentStock.design.designVersion
                    ? `（${currentStock.design.designVersion}）`
                    : ''
                }}
                · {{ cardUsageLabel(currentStock.design.usages) }} · 每卡
                {{ currentStock.design.qsoCapacity }} 条
              </p>
              <p>
                总数 {{ currentStock.inventory.totalQuantity }} · 可用
                {{ currentStock.inventory.available }} 张 · 已占用
                {{ currentStock.inventory.occupied }} 张 · 申请预占
                {{ currentStock.inventory.reserved }} 张
              </p>
              <p v-if="!currentStock.design.enabled" class="qsl-text-amber-700">当前卡款已禁用。</p>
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
              task.state === 'DRAFT' ? '核对后开始建卡' : '核对当前卡款后继续'
            }}</VButton>
          </div>
        </VCard>
        <VCard title="逐卡计划与处理结果" :body-class="['!qsl-p-0']">
          <div
            v-for="item in detail.items.items"
            :key="item.number"
            class="qsl-list-item qsl-border-b qsl-border-gray-100 qsl-space-y-2"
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
            <div class="qsl-table-scroll">
              <table class="qsl-data-table qsl-min-w-[760px]">
                <thead>
                  <tr>
                    <th scope="col">我方完整呼号</th>
                    <TableSortHeader
                      label="对方完整呼号"
                      :direction="callOrder"
                      @sort="callOrder = $event"
                    />
                    <th scope="col">通联时间</th>
                    <th scope="col">模式 / 波段</th>
                    <th scope="col"></th>
                  </tr>
                </thead>
                <tbody>
                  <tr
                    v-for="qso in sortRowsBy(item.qsos, (record) => record.call, callOrder)"
                    :key="qso.qsoId"
                  >
                    <td>
                      {{ qso.stationCallsign || '未填写' }}
                    </td>
                    <td>{{ qso.call || '未填写' }}</td>
                    <td>
                      {{ displayTimeText(displayQsoTime(qso.qsoDate, qso.timeOn, timeZone)) }}
                    </td>
                    <td>{{ qso.mode || '未填写' }} / {{ qso.band || '未填写' }}</td>
                    <td>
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
