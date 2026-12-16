<script setup lang="ts">
import { Dialog, VAlert, VButton, VCard, VPageHeader } from '@halo-dev/components'
import { computed, onMounted, onScopeDispose, ref } from 'vue'
import { requestFailure, writeFailure, type RequestFailure } from '../request-failure'
import {
  telemetryApi,
  telemetryOutcomeLabels,
  type TelemetryPreview,
  type TelemetrySettings,
} from '../telemetry-api'
import { displayInstant, displayTimeText } from '../time-display'
import { useScopedRequest } from '../use-scoped-request'
import { useTimeDisplay } from '../use-time-display'
import PageHeaderContext from '../components/PageHeaderContext.vue'
import RequestState from '../components/RequestState.vue'
import TelemetryReportLog from '../components/TelemetryReportLog.vue'

const saved = useScopedRequest<TelemetrySettings>()
const preview = useScopedRequest<TelemetryPreview>()
const { timeZone } = useTimeDisplay()
const consent = ref(false)
const busy = ref(false)
const error = ref('')
const success = ref('')
const needsReload = ref(false)
const pollError = ref('')
let polling = false
let pollTimer: ReturnType<typeof setInterval> | undefined
let active = true
onScopeDispose(() => {
  active = false
  if (pollTimer !== undefined) clearInterval(pollTimer)
})

const disabled = computed(() => busy.value || saved.loading.value || needsReload.value)
const commandDisabled = computed(() => disabled.value || Boolean(saved.data.value?.auditPending))
const needsStopConfirmation = computed(
  () =>
    saved.data.value &&
    !saved.data.value.enabled &&
    saved.data.value.participationPending &&
    saved.data.value.lastResult.outcome === 'PAUSED',
)
const canParticipate = computed(
  () =>
    !commandDisabled.value &&
    saved.data.value?.receiverConfigured &&
    Boolean(saved.data.value.currentSiteUrl) &&
    consent.value &&
    (!saved.data.value.enabled || saved.data.value.urlChanged),
)
const canRetry = computed(
  () =>
    !commandDisabled.value &&
    saved.data.value?.receiverConfigured &&
    saved.data.value.participationPending,
)
const remoteLabels: Record<TelemetrySettings['remoteState'], string> = {
  UNKNOWN: '尚未确认',
  ENABLED: '已参与，纳入统计',
  STOPPED: '已停止，保留统计',
  EXCLUDED: '已停止，不纳入统计',
}

function accessDenied(failure: RequestFailure) {
  saved.clear()
  preview.clear()
  consent.value = false
  saved.failure.value = failure
}

function time(value: string | null, zone = timeZone.value) {
  if (!value) return '尚无记录'
  try {
    return displayTimeText(displayInstant(value, zone))
  } catch (error) {
    if (!(error instanceof RangeError)) throw error
    return `${value}（浏览器不支持时区 ${zone}，显示 UTC）`
  }
}

async function load() {
  if (busy.value) return
  const value = await saved.run(telemetryApi.get)
  if (!active) return
  if (value) {
    consent.value = false
    needsReload.value = false
    error.value = ''
    success.value = ''
    pollError.value = ''
  } else if (saved.failure.value?.forbidden) {
    preview.clear()
    consent.value = false
  }
}
onMounted(async () => {
  pollTimer = setInterval(() => void refreshStatus(), 5000)
  await load()
})

async function refreshStatus() {
  const before = saved.data.value
  if (
    !before ||
    (!before.enabled && !before.pendingReportId && !before.participationPending) ||
    disabled.value ||
    polling
  )
    return
  polling = true
  try {
    const value = await telemetryApi.get()
    if (!active || disabled.value || saved.data.value?.version !== before.version) return
    saved.data.value = value
    pollError.value = ''
  } catch (cause) {
    if (!active || saved.data.value?.version !== before.version) return
    const failure = requestFailure(cause)
    if (failure.forbidden) accessDenied(failure)
    else pollError.value = failure.message
  } finally {
    polling = false
  }
}

async function inspect() {
  if (disabled.value || !saved.data.value || preview.loading.value) return
  await preview.run(telemetryApi.preview)
  if (preview.failure.value?.forbidden) {
    saved.clear()
    saved.failure.value = preview.failure.value
    consent.value = false
  }
}

async function write(command: () => Promise<TelemetrySettings>, message: string) {
  if (disabled.value || !saved.data.value) return
  busy.value = true
  error.value = ''
  success.value = ''
  try {
    const result = await command()
    if (!active) return
    saved.data.value = result
    consent.value = false
    if (result.lastResult.outcome === 'SUCCEEDED') success.value = message
  } catch (cause) {
    if (!active) return
    const failure = writeFailure(cause)
    error.value = failure.message
    needsReload.value = true
    if (failure.forbidden) {
      saved.clear()
      preview.clear()
      saved.failure.value = requestFailure(cause)
      consent.value = false
    }
  } finally {
    if (active) busy.value = false
  }
}

async function participate() {
  const value = saved.data.value
  if (!value || !canParticipate.value) return
  await write(
    () =>
      telemetryApi.participation({
        version: value.version,
        enabled: true,
        included: true,
        confirmSiteUrl: value.currentSiteUrl,
      }),
    value.urlChanged ? '已确认当前网址并恢复参与。' : '已参与用户体验改善计划。',
  )
}

function stop(included: boolean) {
  const value = saved.data.value
  if (
    !value?.siteId ||
    commandDisabled.value ||
    (included && !value.enabled && !(needsStopConfirmation.value && value.included))
  )
    return
  Dialog.warning({
    title: included ? '停止上报并保留统计？' : '停止上报并标记不统计？',
    description: included
      ? '本站停止后续上报。接收端保留历史数据，最近一份报告继续计入公开汇总。'
      : '本站停止后续上报。接收端保留历史数据，但不再将本站计入公开汇总。历史不会被删除。',
    confirmText: included ? '停止并保留统计' : '停止并不统计',
    confirmType: 'danger',
    cancelText: '取消',
    showCancel: true,
    onConfirm: async () => {
      if (!active || commandDisabled.value || saved.data.value?.version !== value.version) return
      await write(
        () => telemetryApi.participation({ version: value.version, enabled: false, included }),
        included ? '已停止上报，接收端继续保留统计。' : '已停止上报，接收端已将本站排除统计。',
      )
    },
  })
}

async function retry() {
  const value = saved.data.value
  if (!value || !canRetry.value) return
  await write(() => telemetryApi.retry(value.version), '参与状态同步已完成。')
}

async function retryAudit() {
  const value = saved.data.value
  if (!value?.auditPending || disabled.value) return
  await write(() => telemetryApi.retryAudit(value.version), '审计已补记。')
}
</script>

<template>
  <section class="qsl-min-w-0">
    <VPageHeader title="用户体验改善计划">
      <template #actions><PageHeaderContext scope="全站" /></template>
    </VPageHeader>
    <div class="qsl-space-y-4 qsl-p-4">
      <RequestState :loading="saved.loading.value" :failure="saved.failure.value" @retry="load" />
      <VAlert
        v-if="error"
        type="error"
        :closable="false"
        title="请核对操作结果"
        :description="error"
      />
      <VAlert v-if="success" type="success" :closable="false" :title="success" />
      <VAlert
        v-if="pollError"
        type="warning"
        :closable="false"
        title="最新执行状态暂未读取成功"
        :description="pollError"
      />
      <VAlert
        v-if="needsReload && saved.data.value"
        type="warning"
        :closable="false"
        title="请先重新读取当前状态"
        description="请求可能已在服务器执行。核对当前参与状态后，再决定是否继续。"
      />
      <template v-if="saved.data.value">
        <VCard title="参与说明">
          <div class="qsl-space-y-3 qsl-text-sm">
            <p>
              本计划默认关闭，仅由本站超级管理员自愿启用或退出。启用后自动登记，于每日当地时间零点上报。首次启用后等待下一个零点或插件再次启动；本站数量可随时预览。
            </p>
            <p>
              上报时间采用 Halo
              服务器时区。停机期间错过零点时不补报，等待下一个零点。零点时如有报告正在重试，仍会采样，等原报告处理完毕后再发送。
            </p>
            <p>
              已参与的站点在每次插件启动或更新完成后额外上报一次。已有报告仍按原计划重试，不会因重启而重置次数；启动报告等待原报告处理完毕后再提交。
            </p>
            <dl class="qsl-space-y-2">
              <div>
                <dt class="qsl-font-medium">统计接收方</dt>
                <dd class="qsl-break-all">{{ saved.data.value.receiverUrl || '尚未配置' }}</dd>
              </div>
              <div>
                <dt class="qsl-font-medium">本站当前网址</dt>
                <dd class="qsl-break-all">{{ saved.data.value.currentSiteUrl || '尚未配置' }}</dd>
              </div>
            </dl>
            <p>
              上报站点网址、通联记录数、纸卡记录数和电子卡记录数，并单列已有的删除、作废数量；不上传通联明细、呼号、卡片内容、通信地址或联系方式。请求另含站点随机标识、报告标识和采集时间，用于识别和去重。
            </p>
            <p>
              统计包含所有保留记录。接收端每天保留一份，历史长期保存；公开页面和统计图片只展示整体汇总，不展示各站网址和明细。退出可保留统计或标记不统计，两种方式均不删除历史。重新参与会重新纳入统计。
            </p>
          </div>
          <VAlert
            v-if="!saved.data.value.receiverConfigured"
            class="qsl-mt-4"
            type="warning"
            :closable="false"
            title="统计接收方尚未配置"
            description="当前可以预览本站数量，暂不能启用上报。"
          />
        </VCard>

        <VCard title="参与状态">
          <dl class="qsl-mb-4 qsl-space-y-2 qsl-text-sm">
            <div class="qsl-flex qsl-flex-wrap qsl-gap-x-4">
              <dt class="qsl-font-medium">本站上报</dt>
              <dd>
                {{
                  saved.data.value.enabled
                    ? saved.data.value.urlChanged
                      ? '网址变化，已暂停'
                      : '已启用'
                    : '已停止'
                }}
              </dd>
            </div>
            <div class="qsl-flex qsl-flex-wrap qsl-gap-x-4">
              <dt class="qsl-font-medium">本站统计选择</dt>
              <dd>
                {{
                  saved.data.value.siteId
                    ? saved.data.value.included
                      ? '纳入统计'
                      : '不纳入统计'
                    : '尚未参与'
                }}
              </dd>
            </div>
            <div class="qsl-flex qsl-flex-wrap qsl-gap-x-4">
              <dt class="qsl-font-medium">最近确认的接收端状态</dt>
              <dd>{{ remoteLabels[saved.data.value.remoteState] }}</dd>
            </div>
            <div class="qsl-flex qsl-flex-wrap qsl-gap-x-4">
              <dt class="qsl-font-medium">上报时区（Halo 服务器）</dt>
              <dd>{{ saved.data.value.scheduleTimeZone }}</dd>
            </div>
            <div class="qsl-flex qsl-flex-wrap qsl-gap-x-4">
              <dt class="qsl-font-medium">下一次自动上报</dt>
              <dd>
                {{
                  saved.data.value.nextScheduledAt
                    ? time(saved.data.value.nextScheduledAt, saved.data.value.scheduleTimeZone)
                    : '尚未排定'
                }}
              </dd>
            </div>
            <div class="qsl-flex qsl-flex-wrap qsl-gap-x-4">
              <dt class="qsl-font-medium">最近零点采样日期（服务器时区）</dt>
              <dd>{{ saved.data.value.lastScheduledDate || '尚无记录' }}</dd>
            </div>
          </dl>
          <VAlert
            v-if="saved.data.value.participationPending"
            class="qsl-mb-4"
            type="warning"
            :closable="false"
            :title="
              saved.data.value.enabled
                ? '参与决定已保存，接收端尚未确认'
                : '本站已停止上报，接收端尚未确认'
            "
            description="可补办状态同步；接收端确认前，公开汇总可能仍保留原状态。"
          />
          <VAlert
            v-if="needsStopConfirmation"
            class="qsl-mb-4"
            type="warning"
            :closable="false"
            title="请再次确认停止决定"
            description="接收端记录与本站待处理决定存在差异。本站保持停止；核对下方结果后，可再次确认停止及统计选择。补办不会自动覆盖接收端较新的决定。"
          />
          <VAlert
            v-if="saved.data.value.urlChanged"
            class="qsl-mb-4"
            type="warning"
            :closable="false"
            title="本站网址已变化"
            :description="`原登记网址：${saved.data.value.siteUrl}。请核对当前网址后确认继续。`"
          />
          <VAlert
            v-if="saved.data.value.auditPending"
            class="qsl-mb-4"
            type="warning"
            :closable="false"
            title="参与设置审计待补记"
            description="补记完成后可继续操作。"
          />
          <FormKit
            v-if="!saved.data.value.enabled || saved.data.value.urlChanged"
            v-model="consent"
            type="checkbox"
            label="我已核对接收方、本站网址和上报范围，同意参与并纳入整体统计"
            :disabled="commandDisabled || !saved.data.value.receiverConfigured"
            :delay="0"
          />
          <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
            <VButton
              v-if="!saved.data.value.enabled || saved.data.value.urlChanged"
              type="primary"
              :disabled="!canParticipate"
              @click="participate"
              >{{
                saved.data.value.urlChanged
                  ? '确认当前网址并继续'
                  : saved.data.value.siteId
                    ? '重新参与'
                    : '同意并参与'
              }}</VButton
            >
            <VButton
              v-if="saved.data.value.participationPending"
              :disabled="!canRetry"
              @click="retry"
              >补办参与状态同步</VButton
            >
            <VButton
              v-if="
                saved.data.value.siteId &&
                (saved.data.value.enabled || (needsStopConfirmation && saved.data.value.included))
              "
              type="danger"
              :disabled="commandDisabled"
              @click="stop(true)"
              >{{ needsStopConfirmation ? '再次确认停止并保留统计' : '停止并保留统计' }}</VButton
            >
            <VButton
              v-if="
                saved.data.value.siteId &&
                (saved.data.value.enabled || saved.data.value.included || needsStopConfirmation)
              "
              type="danger"
              :disabled="commandDisabled"
              @click="stop(false)"
              >{{ needsStopConfirmation ? '再次确认停止并不统计' : '停止并不统计' }}</VButton
            >
            <VButton v-if="saved.data.value.auditPending" :disabled="disabled" @click="retryAudit"
              >补记审计</VButton
            >
            <VButton :disabled="busy || saved.loading.value" @click="load">重新读取</VButton>
          </div>
        </VCard>

        <VCard title="最近执行结果">
          <dl class="qsl-space-y-2 qsl-text-sm" aria-live="polite">
            <div class="qsl-flex qsl-flex-wrap qsl-gap-x-4">
              <dt class="qsl-font-medium">结果</dt>
              <dd>{{ telemetryOutcomeLabels[saved.data.value.lastResult.outcome] }}</dd>
            </div>
            <div class="qsl-flex qsl-flex-wrap qsl-gap-x-4">
              <dt class="qsl-font-medium">时间</dt>
              <dd>{{ time(saved.data.value.lastResult.at) }}</dd>
            </div>
            <div v-if="saved.data.value.lastResult.message">
              <dt class="qsl-font-medium">说明</dt>
              <dd>{{ saved.data.value.lastResult.message }}</dd>
            </div>
          </dl>
          <p v-if="saved.data.value.pendingReportId" class="qsl-mt-3 qsl-text-sm qsl-text-gray-600">
            当前报告尚未处理完毕。失败后依次间隔 60、180、600 秒自动重试，最多重试 3
            次；期间不再新建报告。倒计时和结果见下方上报记录。
          </p>
        </VCard>

        <VCard title="本站上报预览">
          <template #actions
            ><VButton :disabled="disabled || preview.loading.value" @click="inspect"
              >读取本站数量</VButton
            ></template
          >
          <p class="qsl-mb-3 qsl-text-sm qsl-text-gray-600">
            预览只在本站读取数量，不向接收端发送。删除和作废可能重叠，不能相加计算有效数。
          </p>
          <RequestState
            :loading="preview.loading.value"
            :failure="preview.failure.value"
            @retry="inspect"
          />
          <template v-if="preview.data.value">
            <p class="qsl-mb-3 qsl-break-all qsl-text-sm">网址：{{ preview.data.value.siteUrl }}</p>
            <div class="qsl-overflow-x-auto">
              <table class="qsl-data-table qsl-w-full">
                <thead>
                  <tr>
                    <th scope="col">保留记录</th>
                    <th scope="col">总数</th>
                    <th scope="col">已删除</th>
                    <th scope="col">已作废</th>
                  </tr>
                </thead>
                <tbody>
                  <tr>
                    <th scope="row">通联</th>
                    <td>{{ preview.data.value.counts.qsoTotal }}</td>
                    <td>{{ preview.data.value.counts.qsoDeleted }}</td>
                    <td>不适用</td>
                  </tr>
                  <tr>
                    <th scope="row">纸卡（含眼球卡、待发预制卡）</th>
                    <td>{{ preview.data.value.counts.paperTotal }}</td>
                    <td>{{ preview.data.value.counts.paperDeleted }}</td>
                    <td>{{ preview.data.value.counts.paperVoided }}</td>
                  </tr>
                  <tr>
                    <th scope="row">电子卡</th>
                    <td>{{ preview.data.value.counts.eqslTotal }}</td>
                    <td>不适用</td>
                    <td>{{ preview.data.value.counts.eqslVoided }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
            <p class="qsl-mt-3 qsl-text-sm qsl-text-gray-600">
              采集时间：{{ time(preview.data.value.startedAt) }} 至
              {{ time(preview.data.value.completedAt) }}
            </p>
          </template>
          <p
            v-else-if="!preview.loading.value && !preview.failure.value"
            class="qsl-text-sm qsl-text-gray-600"
          >
            尚未读取本站数量。
          </p>
        </VCard>
        <TelemetryReportLog :revision="saved.data.value.version" @access-denied="accessDenied" />
      </template>
    </div>
  </section>
</template>
