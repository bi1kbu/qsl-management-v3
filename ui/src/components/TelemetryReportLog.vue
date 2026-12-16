<script setup lang="ts">
import { VAlert, VButton, VCard, VEmpty, VModal } from '@halo-dev/components'
import { onScopeDispose, ref, watch } from 'vue'
import TelemetryRequestBody from './TelemetryRequestBody.vue'
import { requestFailure, type RequestFailure } from '../request-failure'
import {
  telemetryApi,
  telemetryTriggerLabels,
  type TelemetryLogPage,
  type TelemetryReportDetail,
  type TelemetryReportLog,
} from '../telemetry-api'
import { displayInstant, displayTimeText } from '../time-display'
import { useScopedRequest } from '../use-scoped-request'
import { useTimeDisplay } from '../use-time-display'
import ListCardHeader from './ListCardHeader.vue'
import ListPagination from './ListPagination.vue'
import RequestState from './RequestState.vue'

const props = defineProps<{ revision: number }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const records = useScopedRequest<TelemetryLogPage>()
const detail = useScopedRequest<TelemetryReportDetail>()
const page = ref(1)
const selectedId = ref<string>()
const { timeZone } = useTimeDisplay()
const now = ref(Date.now())
const refreshError = ref('')
let active = true
let generation = 0
let refreshing = false
const ticker = setInterval(() => (now.value = Date.now()), 1000)
const poller = setInterval(() => void refresh(), 5000)
onScopeDispose(() => {
  active = false
  generation++
  clearInterval(ticker)
  clearInterval(poller)
})

function unresolved(item: TelemetryReportLog) {
  return item.outcome === 'UNKNOWN' || Boolean(item.nextRetryAt)
}

function status(item: TelemetryReportLog) {
  if (item.outcome === 'SUCCEEDED') return '成功'
  if (item.outcome === 'CANCELLED') return '已停止重试'
  if (item.attemptCount === 0 && !item.lastAttemptAt) return '等待上报'
  if (item.outcome === 'UNKNOWN') return '上报中／结果待确认'
  return item.nextRetryAt ? '失败，等待自动重试' : '失败，不再重试'
}

function retryWait(item: TelemetryReportLog) {
  if (!item.nextRetryAt) return ''
  const seconds = Math.max(0, Math.ceil((Date.parse(item.nextRetryAt) - now.value) / 1000))
  return seconds > 0 ? `${seconds} 秒后自动重试` : '等待自动重试结果'
}

function retryCount(item: TelemetryReportLog) {
  return `已重试 ${Math.max(0, item.attemptCount - 1)} / 3 次`
}

function time(value: string | null) {
  return value ? displayTimeText(displayInstant(value, timeZone.value)) : '尚未确认'
}

// 列表不含报文。只更新本次请求开始时仍在查看的同一份报告。
function syncListedDetail(selected: TelemetryReportDetail | undefined) {
  if (!selected || detail.data.value !== selected) return false
  const listed = records.data.value?.items.find((item) => item.reportId === selected.reportId)
  if (!listed) return false
  detail.data.value = { ...listed, requestBody: selected.requestBody }
  return true
}

async function load() {
  const current = ++generation
  const selected = detail.data.value
  await records.run(() => telemetryApi.logs(page.value))
  if (!active || generation !== current) return
  refreshError.value = ''
  syncListedDetail(selected)
  if (records.failure.value?.forbidden) {
    close()
    emit('access-denied', records.failure.value)
  }
}
watch([() => props.revision, page], load, { immediate: true })

async function inspect(reportId: string) {
  selectedId.value = reportId
  await detail.run(() => telemetryApi.log(reportId))
  if (detail.failure.value?.forbidden) {
    records.clear()
    emit('access-denied', detail.failure.value)
    close()
  }
}

async function refresh() {
  if (
    refreshing ||
    records.loading.value ||
    (!records.data.value?.items.some(unresolved) &&
      (!detail.data.value || !unresolved(detail.data.value)))
  )
    return
  refreshing = true
  const current = generation
  const selected = detail.data.value
  try {
    const value = await telemetryApi.logs(page.value)
    if (!active || current !== generation) return
    records.data.value = value
    records.failure.value = undefined
    refreshError.value = ''
    if (
      selected &&
      detail.data.value === selected &&
      !syncListedDetail(selected) &&
      unresolved(selected)
    ) {
      const updated = await telemetryApi.log(selected.reportId)
      if (active && current === generation && detail.data.value === selected)
        detail.data.value = updated
    }
  } catch (cause) {
    if (!active || current !== generation) return
    const failure = requestFailure(cause)
    if (failure.forbidden) {
      records.clear()
      close()
      emit('access-denied', failure)
    } else refreshError.value = failure.message
  } finally {
    refreshing = false
  }
}

function close() {
  selectedId.value = undefined
  detail.clear()
}
</script>

<template>
  <VCard>
    <template #header>
      <ListCardHeader title="上报记录">
        <VButton :disabled="records.loading.value" @click="load">刷新上报记录</VButton>
      </ListCardHeader>
    </template>
    <p class="qsl-mb-3 qsl-text-sm qsl-text-gray-600">
      发送失败后，插件会依次等待 1 分钟、3 分钟和 10 分钟再试，最多重试 3
      次。重试结果会更新在原记录中。
    </p>
    <RequestState :loading="records.loading.value" :failure="records.failure.value" @retry="load" />
    <VAlert
      v-if="refreshError"
      type="warning"
      :closable="false"
      title="暂时无法获取最新上报结果"
      :description="refreshError"
    />
    <VEmpty
      v-if="records.data.value?.total === 0"
      title="暂无上报记录"
      message="参与后，您可以在这里查看每次上报的内容和结果。"
    />
    <div v-if="records.data.value?.items.length" class="qsl-overflow-x-auto">
      <table class="qsl-data-table qsl-w-full">
        <thead>
          <tr>
            <th scope="col">报告生成时间</th>
            <th scope="col">方式</th>
            <th scope="col">采集完成时间</th>
            <th scope="col">插件版本</th>
            <th scope="col">通联／纸卡／电子卡</th>
            <th scope="col">结果</th>
            <th scope="col">操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="item in records.data.value.items" :key="item.reportId">
            <td>{{ time(item.createdAt) }}</td>
            <td>{{ telemetryTriggerLabels[item.trigger] }}</td>
            <td>{{ time(item.report.completedAt) }}</td>
            <td>{{ item.report.pluginVersion }}</td>
            <td>
              {{ item.report.counts.qsoTotal }}／{{ item.report.counts.paperTotal }}／{{
                item.report.counts.eqslTotal
              }}
            </td>
            <td>
              <p>{{ status(item) }}</p>
              <p v-if="item.outcome !== 'SUCCEEDED'" class="qsl-text-xs qsl-text-gray-600">
                {{ item.message }}
              </p>
              <p v-if="item.attemptCount > 0" class="qsl-text-xs qsl-text-gray-600">
                {{ retryCount(item) }}
              </p>
              <p v-if="item.nextRetryAt" class="qsl-text-xs">
                {{ retryWait(item) }}
              </p>
            </td>
            <td><VButton size="xs" @click="inspect(item.reportId)">查看上报内容</VButton></td>
          </tr>
        </tbody>
      </table>
    </div>
    <template v-if="records.data.value" #footer>
      <ListPagination
        :page="page"
        :size="records.data.value.size"
        :total="records.data.value.total"
        :disabled="records.loading.value"
        @change="page = $event"
      />
    </template>
  </VCard>
  <VModal
    v-if="selectedId"
    title="本次上报内容与结果"
    :width="800"
    :mount-to-body="true"
    @close="close"
  >
    <div class="qsl-space-y-4">
      <RequestState
        :loading="detail.loading.value"
        :failure="detail.failure.value"
        @retry="inspect(selectedId)"
      />
      <template v-if="detail.data.value">
        <VAlert
          :closable="false"
          :type="
            detail.data.value.outcome === 'SUCCEEDED'
              ? 'success'
              : detail.data.value.outcome === 'FAILED'
                ? 'error'
                : 'warning'
          "
          :title="status(detail.data.value)"
          :description="detail.data.value.message"
        />
        <dl class="qsl-grid qsl-gap-3 qsl-text-sm sm:qsl-grid-cols-2">
          <div>
            <dt class="qsl-text-gray-500">提交方式</dt>
            <dd>{{ telemetryTriggerLabels[detail.data.value.trigger] }}</dd>
          </div>
          <div>
            <dt class="qsl-text-gray-500">插件版本</dt>
            <dd>{{ detail.data.value.report.pluginVersion }}</dd>
          </div>
          <div>
            <dt class="qsl-text-gray-500">报告生成时间</dt>
            <dd>{{ time(detail.data.value.createdAt) }}</dd>
          </div>
          <div>
            <dt class="qsl-text-gray-500">最近一次提交</dt>
            <dd>{{ time(detail.data.value.lastAttemptAt) }}</dd>
          </div>
          <div>
            <dt class="qsl-text-gray-500">自动重试</dt>
            <dd>{{ retryCount(detail.data.value) }}</dd>
            <dd v-if="detail.data.value.nextRetryAt">
              {{ retryWait(detail.data.value) }}（{{ time(detail.data.value.nextRetryAt) }}）
            </dd>
          </div>
          <div>
            <dt class="qsl-text-gray-500">结果确认时间</dt>
            <dd>{{ time(detail.data.value.finishedAt) }}</dd>
          </div>
          <div>
            <dt class="qsl-text-gray-500">报告编号</dt>
            <dd class="qsl-break-all">{{ detail.data.value.report.reportId }}</dd>
          </div>
          <div>
            <dt class="qsl-text-gray-500">统计接收方</dt>
            <dd class="qsl-break-all">{{ detail.data.value.receiverUrl }}</dd>
          </div>
          <div>
            <dt class="qsl-text-gray-500">本次上报的站点网址</dt>
            <dd class="qsl-break-all">{{ detail.data.value.siteUrl }}</dd>
          </div>
          <div>
            <dt class="qsl-text-gray-500">采集开始时间</dt>
            <dd>{{ time(detail.data.value.report.startedAt) }}</dd>
          </div>
          <div>
            <dt class="qsl-text-gray-500">采集完成时间</dt>
            <dd>{{ time(detail.data.value.report.completedAt) }}</dd>
          </div>
        </dl>
        <div class="qsl-overflow-x-auto">
          <table class="qsl-data-table qsl-w-full">
            <thead>
              <tr>
                <th scope="col">本次上报记录</th>
                <th scope="col">总数</th>
                <th scope="col">已删除</th>
                <th scope="col">已作废</th>
              </tr>
            </thead>
            <tbody>
              <tr>
                <th scope="row">通联</th>
                <td>{{ detail.data.value.report.counts.qsoTotal }}</td>
                <td>{{ detail.data.value.report.counts.qsoDeleted }}</td>
                <td>不适用</td>
              </tr>
              <tr>
                <th scope="row">纸卡（含眼球卡、待发预制卡）</th>
                <td>{{ detail.data.value.report.counts.paperTotal }}</td>
                <td>{{ detail.data.value.report.counts.paperDeleted }}</td>
                <td>{{ detail.data.value.report.counts.paperVoided }}</td>
              </tr>
              <tr>
                <th scope="row">电子卡</th>
                <td>{{ detail.data.value.report.counts.eqslTotal }}</td>
                <td>不适用</td>
                <td>{{ detail.data.value.report.counts.eqslVoided }}</td>
              </tr>
            </tbody>
          </table>
        </div>
        <p class="qsl-text-sm qsl-text-gray-600">
          这里显示的是生成报告时的数据。同一张纸卡可能既已删除又已作废。
        </p>
        <details class="qsl-text-sm">
          <summary class="qsl-cursor-pointer">查看编号和版本信息</summary>
          <p class="qsl-mt-2 qsl-break-all">站点编号：{{ detail.data.value.siteId }}</p>
          <p>上报协议版本：{{ detail.data.value.report.protocolVersion }}</p>
          <p>参与设置版本：{{ detail.data.value.report.revision }}</p>
        </details>
        <TelemetryRequestBody :key="detail.data.value.reportId" :data="detail.data.value" />
      </template>
    </div>
    <template #footer>
      <VButton :disabled="detail.loading.value" @click="inspect(selectedId)">刷新本次结果</VButton>
      <VButton @click="close">关闭</VButton>
    </template>
  </VModal>
</template>
