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
import TelemetryRequestBody from '../components/TelemetryRequestBody.vue'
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
const needsConsent = computed(() =>
  Boolean(saved.data.value?.enabled && saved.data.value.consentProtocolVersion !== 2),
)
const canParticipate = computed(
  () =>
    !commandDisabled.value &&
    saved.data.value?.receiverConfigured &&
    Boolean(saved.data.value.currentSiteUrl) &&
    consent.value &&
    (!saved.data.value.enabled || saved.data.value.urlChanged || needsConsent.value),
)
const canRetry = computed(
  () =>
    !commandDisabled.value &&
    saved.data.value?.receiverConfigured &&
    saved.data.value.participationPending &&
    !needsConsent.value,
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
    if (
      value.currentSiteUrl !== before.currentSiteUrl ||
      value.receiverUrl !== before.receiverUrl
    ) {
      consent.value = false
      preview.clear()
    }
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
        consentProtocolVersion: 2,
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
    title: included ? '停止上报并保留本站统计？' : '停止上报并将本站移出统计？',
    description: included
      ? '本站将停止发送新报告。接收方会保留历史数据，并将最近一份报告继续计入公开统计。'
      : '本站将停止发送新报告。接收方会保留历史数据，公开统计将不再包含本站。',
    confirmText: included ? '停止并保留统计' : '停止并移出统计',
    confirmType: 'danger',
    cancelText: '取消',
    showCancel: true,
    onConfirm: async () => {
      if (!active || commandDisabled.value || saved.data.value?.version !== value.version) return
      await write(
        () => telemetryApi.participation({ version: value.version, enabled: false, included }),
        included ? '已停止上报，本站仍计入公开统计。' : '已停止上报，本站已移出公开统计。',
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
  await write(() => telemetryApi.retryAudit(value.version), '已补记操作日志。')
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
        title="暂时无法获取最新状态"
        :description="pollError"
      />
      <VAlert
        v-if="needsReload && saved.data.value"
        type="warning"
        :closable="false"
        title="请先刷新参与状态"
        description="上一次操作可能已经生效。请先刷新页面，核对参与状态后再继续。"
      />
      <template v-if="saved.data.value">
        <VCard title="参与说明">
          <div class="qsl-space-y-3 qsl-text-sm">
            <p>
              您的参与有助于我们了解各版本的使用情况，改进通联记录和卡片管理功能。本计划默认关闭。本站超级管理员可以自愿参加，也可以随时退出。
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
            <div>
              <p><strong>会发送哪些信息？</strong></p>
              <p>
                每份报告包含插件版本、通联记录数、纸卡数和电子卡数，并单列其中已删除、已作废的数量。为避免重复统计，报告还包含随机生成的站点编号、报告编号和统计时间。
              </p>
              <p>
                插件不会发送呼号、通联明细、卡片内容、通信地址或联系方式。您可以先在下方预览，预览时不会发送任何信息。
              </p>
            </div>
            <div>
              <p><strong>何时发送？</strong></p>
              <p>
                首次参与时，插件只登记本站网址，不会立即发送统计报告。此后，插件每天零点（按服务器时间）和每次成功启动后各发送一次报告。停机期间错过的报告不会补发。
              </p>
            </div>
            <div>
              <p><strong>谁能查看这些信息？</strong></p>
              <p>
                接收方只公开总体统计和按主版本（2.x、3.x）汇总的数据。本站网址、具体插件版本和本站统计记录仅供接收站超级管理员查看。
              </p>
            </div>
            <div>
              <p><strong>如何退出？</strong></p>
              <p>
                在“参与状态”中停止上报时，您可以选择是否将本站最后一份报告继续计入公开统计。无论您如何选择，接收方都会长期保留历史记录。
              </p>
            </div>
            <p>在 2.x 和 3.x 之间切换时，本站会保留您的选择和上报记录，仍按一个站点统计。</p>
          </div>
          <VAlert
            v-if="!saved.data.value.receiverConfigured"
            class="qsl-mt-4"
            type="warning"
            :closable="false"
            title="暂时无法向接收方发送数据"
            description="请联系站点维护人员核对接收地址。您仍可预览本站数据。"
          />
        </VCard>

        <VCard title="参与状态">
          <dl class="qsl-mb-4 qsl-space-y-2 qsl-text-sm">
            <div class="qsl-flex qsl-flex-wrap qsl-gap-x-4">
              <dt class="qsl-font-medium">本站上报</dt>
              <dd>
                {{
                  needsConsent
                    ? '已暂停，等待您确认上报内容'
                    : saved.data.value.enabled
                      ? saved.data.value.urlChanged
                        ? '已暂停，等待您确认本站网址'
                        : '已启用'
                      : '已停止'
                }}
              </dd>
            </div>
            <div class="qsl-flex qsl-flex-wrap qsl-gap-x-4">
              <dt class="qsl-font-medium">是否计入公开统计</dt>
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
              <dt class="qsl-font-medium">接收方上次确认的状态</dt>
              <dd>{{ remoteLabels[saved.data.value.remoteState] }}</dd>
            </div>
            <div class="qsl-flex qsl-flex-wrap qsl-gap-x-4">
              <dt class="qsl-font-medium">服务器时区</dt>
              <dd>{{ saved.data.value.scheduleTimeZone }}</dd>
            </div>
            <div class="qsl-flex qsl-flex-wrap qsl-gap-x-4">
              <dt class="qsl-font-medium">下次定时上报</dt>
              <dd>
                {{
                  saved.data.value.nextScheduledAt
                    ? time(saved.data.value.nextScheduledAt, saved.data.value.scheduleTimeZone)
                    : '尚未排定'
                }}
              </dd>
            </div>
            <div class="qsl-flex qsl-flex-wrap qsl-gap-x-4">
              <dt class="qsl-font-medium">上次定时统计日期</dt>
              <dd>{{ saved.data.value.lastScheduledDate || '尚无记录' }}</dd>
            </div>
          </dl>
          <VAlert
            v-if="saved.data.value.participationPending && !needsConsent"
            class="qsl-mb-4"
            type="warning"
            :closable="false"
            :title="
              saved.data.value.enabled
                ? '已保存您的选择，正在等待接收方确认'
                : '本站已停止上报，正在等待接收方确认'
            "
            description="您可以点击“重新同步参与状态”。接收方确认前，公开统计可能仍按您之前的选择显示。"
          />
          <VAlert
            v-if="needsStopConfirmation"
            class="qsl-mb-4"
            type="warning"
            :closable="false"
            title="请再次确认是否保留统计"
            description="本站已停止上报，但接收方记录的选择与本站不同。请查看下方的操作结果，再确认是否将本站计入公开统计。"
          />
          <VAlert
            v-if="saved.data.value.urlChanged"
            class="qsl-mb-4"
            type="warning"
            :closable="false"
            title="本站网址已更改"
            :description="`原登记网址：${saved.data.value.siteUrl}。请核对新网址，确认后再继续上报。`"
          />
          <VAlert
            v-if="saved.data.value.auditPending"
            class="qsl-mb-4"
            type="warning"
            :closable="false"
            title="上次更改尚未记入操作日志"
            description="请点击“补记操作日志”，完成后即可继续。"
          />
          <VAlert
            v-if="needsConsent"
            class="qsl-mb-4"
            type="warning"
            :closable="false"
            title="上报内容新增了插件版本，请重新确认"
            description="插件已暂停自动统计和上报。请阅读新的参与说明，再决定是否继续参与。您也可以直接停止上报。"
          />
          <FormKit
            v-if="!saved.data.value.enabled || saved.data.value.urlChanged || needsConsent"
            v-model="consent"
            type="checkbox"
            label="我已核对接收方和本站网址，同意按上述说明发送本站网址、插件版本和统计数据，并将本站计入公开统计。此选择适用于 2.x 和 3.x。"
            :disabled="commandDisabled || !saved.data.value.receiverConfigured"
            :delay="0"
          />
          <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
            <VButton
              v-if="!saved.data.value.enabled || saved.data.value.urlChanged || needsConsent"
              type="primary"
              :disabled="!canParticipate"
              @click="participate"
              >{{
                saved.data.value.urlChanged
                  ? '确认当前网址并继续'
                  : needsConsent
                    ? '同意并继续参与'
                    : saved.data.value.siteId
                      ? '重新参与'
                      : '同意并参与'
              }}</VButton
            >
            <VButton
              v-if="saved.data.value.participationPending && !needsConsent"
              :disabled="!canRetry"
              @click="retry"
              >重新同步参与状态</VButton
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
              >{{ needsStopConfirmation ? '再次确认停止并移出统计' : '停止并移出统计' }}</VButton
            >
            <VButton v-if="saved.data.value.auditPending" :disabled="disabled" @click="retryAudit"
              >补记操作日志</VButton
            >
            <VButton :disabled="busy || saved.loading.value" @click="load">刷新状态</VButton>
          </div>
        </VCard>

        <VCard title="最近一次操作结果">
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
          <p
            v-if="saved.data.value.pendingReportId && !needsConsent"
            class="qsl-mt-3 qsl-text-sm qsl-text-gray-600"
          >
            这份报告还在处理中。您可以在下方的“上报记录”中查看进度和重试时间。
          </p>
        </VCard>

        <VCard title="本站上报预览">
          <template #actions
            ><VButton :disabled="disabled || preview.loading.value" @click="inspect"
              >预览上报内容</VButton
            ></template
          >
          <p class="qsl-mb-3 qsl-text-sm qsl-text-gray-600">
            预览只在本站进行，不会发送数据。总数包含本站仍保留的已删除或已作废记录。同一张纸卡可能既已删除又已作废，请勿将这两项数量相加。
          </p>
          <RequestState
            :loading="preview.loading.value"
            :failure="preview.failure.value"
            @retry="inspect"
          />
          <template v-if="preview.data.value">
            <p class="qsl-mb-3 qsl-text-sm">插件版本：{{ preview.data.value.pluginVersion }}</p>
            <p class="qsl-mb-3 qsl-break-all qsl-text-sm">
              本站网址：{{ preview.data.value.siteUrl }}
            </p>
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
            <TelemetryRequestBody :data="preview.data.value" />
          </template>
          <p
            v-else-if="!preview.loading.value && !preview.failure.value"
            class="qsl-text-sm qsl-text-gray-600"
          >
            点击“预览上报内容”即可查看本站当前的统计数据。
          </p>
        </VCard>
        <TelemetryReportLog :revision="saved.data.value.version" @access-denied="accessDenied" />
      </template>
    </div>
  </section>
</template>
