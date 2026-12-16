<script setup lang="ts">
import { VAlert, VButton, VModal } from '@halo-dev/components'
import { computed, onUnmounted, ref } from 'vue'
import type { CallsignInstance } from '../api'
import { receivedApi, type ReceivedSummary } from '../received-api'
import { receivedDateValid } from '../received-form'
import { writeFailure } from '../request-failure'

const props = defineProps<{
  instance: CallsignInstance
  records: readonly ReceivedSummary[]
}>()
const emit = defineEmits<{
  close: []
  completed: [resolvedIds: string[]]
}>()

type ResultState = 'CHANGED' | 'UNCHANGED' | 'FAILED' | 'UNKNOWN' | 'UNPROCESSED'
const stateLabels: Record<ResultState, string> = {
  CHANGED: '已改',
  UNCHANGED: '未变化',
  FAILED: '失败',
  UNKNOWN: '结果未知',
  UNPROCESSED: '未处理',
}
const receivedDate = ref('')
const busy = ref(false)
const finished = ref(false)
const stopped = ref('')
const results = ref(
  props.records.map((record) => ({
    id: record.id,
    number: record.number,
    call: record.call,
    state: 'UNPROCESSED' as ResultState,
    message: '尚未提交。',
  })),
)
const counts = computed(() => {
  const count = { CHANGED: 0, UNCHANGED: 0, FAILED: 0, UNKNOWN: 0, UNPROCESSED: 0 }
  for (const result of results.value) count[result.state]++
  return count
})
const allowed = computed(() => props.instance.permissions.p03Operate && !props.instance.blocked)
const dateError = computed(() =>
  receivedDate.value && !receivedDateValid(receivedDate.value)
    ? '请填写真实的收到日期（UTC），格式为 YYYY-MM-DD。'
    : '',
)
let active = true
onUnmounted(() => {
  active = false
})

async function changeDate() {
  if (
    busy.value ||
    finished.value ||
    !allowed.value ||
    !props.records.length ||
    !receivedDateValid(receivedDate.value)
  )
    return
  const callsignId = props.instance.callsignId
  const targetDate = receivedDate.value
  busy.value = true
  try {
    for (let index = 0; index < props.records.length; index++) {
      if (!active || props.instance.callsignId !== callsignId) break
      if (!allowed.value) {
        stopped.value = '当前权限或实例状态已变化，已停止后续提交。'
        break
      }
      const record = props.records[index]
      const result = results.value[index]
      try {
        const updated = await receivedApi.changeDate(callsignId, record.id, {
          version: record.version,
          receivedDate: targetDate,
        })
        result.state = record.receivedDate === targetDate ? 'UNCHANGED' : 'CHANGED'
        result.message =
          result.state === 'UNCHANGED' ? '原日期已是所选日期。' : `收到日期已更正为 ${targetDate}。`
        if (updated.auditPending) {
          result.message += '审计待补记。'
          stopped.value = '当前更正的审计尚未完成，已停止后续提交，请先到详情核对。'
          break
        }
      } catch (cause) {
        const failure = writeFailure(cause)
        result.state = failure.status === undefined || failure.status >= 500 ? 'UNKNOWN' : 'FAILED'
        result.message = failure.message
        if (failure.status === 400 && record.kind !== 'OTHER' && !record.call?.trim())
          result.message += '请前往详情补齐对方完整呼号后再更正。'
        if (![400, 404, 409].includes(failure.status ?? 0)) {
          stopped.value = '已停止后续提交。请先核对逐条结果；本次操作不会重发请求。'
          break
        }
      }
    }
  } finally {
    busy.value = false
    finished.value = true
    if (active && props.instance.callsignId === callsignId)
      emit(
        'completed',
        results.value
          .filter((result) => result.state === 'CHANGED' || result.state === 'UNCHANGED')
          .map((result) => result.id),
      )
  }
}
</script>

<template>
  <VModal
    title="批量更正收卡日期"
    :width="680"
    :mount-to-body="true"
    :layer-closable="false"
    @close="!busy && emit('close')"
  >
    <div class="qsl-space-y-4">
      <p class="qsl-text-sm">
        将所选 {{ records.length }} 条收卡记录的收到日期统一更正为以下日期。
      </p>
      <FormKit
        v-model="receivedDate"
        type="date"
        label="收到日期（UTC）"
        validation="required"
        :disabled="busy || finished || !allowed"
        :delay="0"
      />
      <VAlert v-if="dateError" type="error" :closable="false" :description="dateError" />
      <VAlert
        v-if="!allowed"
        type="warning"
        :closable="false"
        description="当前权限或实例状态不允许更正收卡日期。"
      />
      <p class="qsl-text-sm qsl-text-gray-500">
        可更正 QSL 卡、眼球卡及其他纪念物。历史记录缺少必填资料时，请先到详情补齐。
        收发关联及发卡快照保持原样，此操作不会重新发送邮件通知。
      </p>
      <template v-if="busy || finished">
        <p class="qsl-text-sm" role="status">
          已改 {{ counts.CHANGED }} 条 · 未变化 {{ counts.UNCHANGED }} 条 · 失败
          {{ counts.FAILED }} 条 · 结果未知 {{ counts.UNKNOWN }} 条 · 未处理
          {{ counts.UNPROCESSED }} 条
        </p>
        <VAlert v-if="stopped" type="warning" :closable="false" :description="stopped" />
        <ul class="qsl-max-h-64 qsl-divide-y qsl-divide-gray-100 qsl-overflow-y-auto">
          <li
            v-for="result in results"
            :key="result.id"
            class="qsl-break-words qsl-py-2 qsl-text-sm"
          >
            <strong>{{ result.number }} · {{ result.call || '未知呼号' }}</strong>
            · {{ stateLabels[result.state] }}
            <p>{{ result.message }}</p>
          </li>
        </ul>
        <p v-if="finished" class="qsl-text-xs qsl-text-gray-500">
          关闭后刷新列表。版本冲突、结果未知或缺项记录，请先到详情核对当前资料。
        </p>
      </template>
    </div>
    <template #footer>
      <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
        <VButton
          v-if="!finished"
          :disabled="busy || !allowed || !records.length || !receivedDateValid(receivedDate)"
          :loading="busy"
          @click="changeDate"
          >确认更正 {{ records.length }} 条日期</VButton
        >
        <VButton type="secondary" :disabled="busy" @click="emit('close')">关闭</VButton>
      </div>
    </template>
  </VModal>
</template>
