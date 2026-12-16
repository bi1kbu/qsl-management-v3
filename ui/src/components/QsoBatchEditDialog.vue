<script setup lang="ts">
import { Dialog, VAlert, VButton, VModal } from '@halo-dev/components'
import { computed, onUnmounted, ref } from 'vue'
import type { CallsignInstance, Qso, RequestFailure } from '../api'
import {
  qsoOverwriteInput,
  runQsoBatch,
  type QsoBatchCommand,
  type QsoBatchResult,
  type QsoOverwriteField,
} from '../qso-batch-edit'
import { getQsoFieldOptions } from '../qso-field-options'
import { qsoMissingFields } from '../qso-form'
import { requestFailure } from '../request-failure'
import ActivityPicker from './ActivityPicker.vue'
import QsoModeInput from './QsoModeInput.vue'

const props = defineProps<{
  instance: CallsignInstance
  records: readonly Qso[]
  activityFilter: string
  initialMode?: 'fill' | 'delete'
}>()
const emit = defineEmits<{
  close: []
  completed: [resolvedIds: string[]]
  'access-denied': [failure: RequestFailure]
}>()

const mode = ref<'fill' | 'activity' | 'overwrite' | 'delete'>(props.initialMode ?? 'fill')
const activityId = ref('')
const activityName = ref('')
const overwriteField = ref<QsoOverwriteField>('mode')
const overwriteValue = ref('')
const confirmIncomplete = ref(false)
const busy = ref(false)
const finished = ref(false)
const stopRequested = ref(false)
const preparationError = ref('')
const results = ref<QsoBatchResult[]>([])
const canEdit = computed(() => props.instance.permissions.p02Operate && !props.instance.blocked)
const canDelete = computed(() => props.instance.permissions.p02Manage && !props.instance.blocked)
const savedCount = computed(() => results.value.filter((row) => row.outcome === 'saved').length)
const failedCount = computed(() => results.value.filter((row) => row.outcome === 'failed').length)
const unknownCount = computed(
  () => results.value.filter((row) => row.outcome === 'unconfirmed').length,
)
const incompleteRecords = computed(() =>
  mode.value !== 'overwrite' || !overwriteValue.value.trim()
    ? []
    : props.records.flatMap((qso) => {
        const missing = qsoMissingFields(
          qsoOverwriteInput(qso, overwriteField.value, overwriteValue.value),
        )
        return missing.length ? [{ qsoId: qso.qsoId, call: qso.call || qso.qsoId, missing }] : []
      }),
)
const overwriteLabel = computed(
  () =>
    ({ mode: '模式', freq: '频率', qth: '对方通联地点', notes: '我方笔记（原备注）' })[
      overwriteField.value
    ],
)
const canSubmit = computed(
  () =>
    props.records.length > 0 &&
    !busy.value &&
    !finished.value &&
    (mode.value === 'delete'
      ? canDelete.value
      : canEdit.value &&
        (mode.value === 'activity'
          ? Boolean(activityId.value)
          : mode.value === 'overwrite' &&
            Boolean(overwriteValue.value.trim()) &&
            (!incompleteRecords.value.length || confirmIncomplete.value))),
)
const fillRoute = computed(() => ({
  name: 'QslQsoFills',
  query: {
    callsignId: props.instance.callsignId,
    ...(props.records.length
      ? { scope: 'SELECTED', qsoIds: props.records.map((qso) => qso.qsoId).join(',') }
      : props.activityFilter
        ? { scope: 'ACTIVITY', activityId: props.activityFilter }
        : {}),
  },
}))
let active = true
onUnmounted(() => {
  active = false
})

function changeOverwriteField() {
  overwriteValue.value = ''
  confirmIncomplete.value = false
}

function close() {
  if (busy.value) stopRequested.value = true
  else emit('close')
}

async function execute() {
  if (!active || !canSubmit.value) return
  const callsignId = props.instance.callsignId
  const records = [...props.records]
  let command: QsoBatchCommand
  if (mode.value === 'delete') command = { action: 'delete' }
  else if (mode.value === 'activity') command = { action: 'activity', activityId: activityId.value }
  else if (mode.value === 'overwrite') {
    command = {
      action: 'overwrite',
      field: overwriteField.value,
      value: overwriteValue.value,
      confirmIncomplete: confirmIncomplete.value,
    }
  } else return
  busy.value = true
  stopRequested.value = false
  preparationError.value = ''
  try {
    if (command.action === 'overwrite' && command.field === 'freq') {
      try {
        command.bands = (await getQsoFieldOptions()).bands
      } catch (cause) {
        preparationError.value = '未开始修改：无法读取波段目录。' + requestFailure(cause).message
        return
      }
    }
    await runQsoBatch(
      callsignId,
      records,
      command,
      () =>
        !active ||
        stopRequested.value ||
        props.instance.callsignId !== callsignId ||
        (command.action === 'delete' ? !canDelete.value : !canEdit.value),
      (result) => results.value.push(result),
    )
    finished.value = true
    if (active) {
      emit(
        'completed',
        results.value.filter((row) => row.outcome === 'saved').map((row) => row.qsoId),
      )
    }
  } finally {
    busy.value = false
  }
}

function submit() {
  if (!canSubmit.value) return
  if (mode.value !== 'delete') {
    void execute()
    return
  }
  Dialog.warning({
    title: '删除所选 ' + props.records.length + ' 条通联？',
    description:
      '所选记录将从普通查询中隐藏，仍可在已删除记录中查看。删除保留原内容、来源、引用和已有卡片关联，不删除卡片、不释放库存耗用。本次逐条执行，已完成的删除不会自动撤销。',
    confirmText: '删除 ' + props.records.length + ' 条通联',
    confirmType: 'danger',
    cancelText: '取消',
    showCancel: true,
    onConfirm: execute,
  })
}
</script>

<template>
  <VModal
    :title="mode === 'delete' ? '批量删除通联' : '批量编辑'"
    :width="680"
    :mount-to-body="true"
    :layer-closable="false"
    @close="close"
  >
    <div class="qsl-space-y-4">
      <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
        <VButton
          v-if="canEdit"
          :type="mode === 'fill' ? 'primary' : 'secondary'"
          :aria-pressed="mode === 'fill'"
          :disabled="busy || finished"
          @click="mode = 'fill'"
          >批量补空</VButton
        >
        <VButton
          v-if="canEdit"
          :type="mode === 'activity' ? 'primary' : 'secondary'"
          :aria-pressed="mode === 'activity'"
          :disabled="busy || finished"
          @click="mode = 'activity'"
          >批量修改活动</VButton
        >
        <VButton
          v-if="canEdit"
          :type="mode === 'overwrite' ? 'primary' : 'secondary'"
          :aria-pressed="mode === 'overwrite'"
          :disabled="busy || finished"
          @click="mode = 'overwrite'"
          >批量覆盖字段</VButton
        >
        <VButton
          v-if="canDelete"
          type="danger"
          :aria-pressed="mode === 'delete'"
          :disabled="busy || finished"
          @click="mode = 'delete'"
          >批量删除</VButton
        >
      </div>
      <p v-if="mode === 'fill'" class="qsl-text-sm">
        {{
          records.length
            ? '补全所选 ' + records.length + ' 条通联中的空字段。'
            : '可按导入批次、活动或手动选择通联补全空字段。'
        }}
      </p>
      <template v-else>
        <p v-if="!records.length" class="qsl-text-sm">请先在通联记录中勾选要处理的通联。</p>
        <template v-else>
          <p class="qsl-text-sm">已选 {{ records.length }} 条通联，包括翻页前已勾选的记录。</p>
          <template v-if="mode === 'activity'">
            <p class="qsl-text-sm">
              此次操作只更新通联的活动绑定和活动名称，已有卡片继续使用原快照。
            </p>
            <ActivityPicker
              :callsign-id="instance.callsignId"
              :selected-id="activityId"
              :selected-name="activityName"
              button-label="选择目标活动"
              title="选择目标活动"
              :disabled="busy || finished"
              @select="activityId = $event"
              @select-name="activityName = $event"
              @access-denied="emit('access-denied', $event)"
            />
          </template>
          <template v-else-if="mode === 'overwrite'">
            <p class="qsl-text-sm">
              每次将一个字段统一替换为下方内容，已有值也会覆盖。其他字段和已建卡快照保留。
              覆盖内容必填，本入口不清空字段。
            </p>
            <FormKit
              v-model="overwriteField"
              type="select"
              label="要覆盖的字段"
              :options="[
                { value: 'mode', label: '模式' },
                { value: 'freq', label: '频率（MHz）' },
                { value: 'qth', label: '对方通联地点' },
                { value: 'notes', label: '我方笔记（原备注）' },
              ]"
              :disabled="busy || finished"
              @input="changeOverwriteField"
            />
            <QsoModeInput
              v-if="overwriteField === 'mode'"
              v-model="overwriteValue"
              :disabled="busy || finished"
              required
            />
            <FormKit
              v-else
              v-model="overwriteValue"
              :type="overwriteField === 'notes' ? 'textarea' : 'text'"
              :label="'新的' + overwriteLabel"
              :maxlength="overwriteField === 'notes' ? 10000 : overwriteField === 'qth' ? 500 : 32"
              :disabled="busy || finished"
              :delay="0"
            />
            <p v-if="overwriteField === 'mode'" class="qsl-text-xs qsl-text-gray-500">
              保留每条记录原有的子模式；与新模式不匹配的记录会列为失败，其余继续处理。
            </p>
            <p v-else-if="overwriteField === 'freq'" class="qsl-text-xs qsl-text-gray-500">
              频率填写大于 0 的 MHz
              十进制数。已有波段保留，冲突记录列为失败；空波段仅在能够唯一推导时补入。
            </p>
            <VAlert
              v-else-if="overwriteField === 'notes'"
              type="warning"
              :closable="false"
              description="我方笔记将整段替换。此字段可能包含从 2.x 迁入的原备注、原频率或其他无法转换的历史原文，请先核对所选记录。"
            />
            <template v-if="incompleteRecords.length">
              <VAlert
                type="warning"
                :closable="false"
                :description="
                  incompleteRecords.length +
                  ' 条通联在本次覆盖后仍缺少最低资料。未知内容可以留空，保存前须明确确认。'
                "
              />
              <details class="qsl-text-sm">
                <summary>查看仍有缺项的通联</summary>
                <ul class="qsl-max-h-40 qsl-overflow-y-auto">
                  <li v-for="row in incompleteRecords" :key="row.qsoId" class="qsl-py-1">
                    {{ row.call }} · {{ row.missing.join(' ') }}
                  </li>
                </ul>
              </details>
              <FormKit
                v-model="confirmIncomplete"
                type="checkbox"
                label="我已核对并确认保留以上缺项，本次仅覆盖指定字段"
                :disabled="busy || finished"
              />
            </template>
          </template>
          <VAlert
            v-else-if="mode === 'delete'"
            type="warning"
            :closable="false"
            description="删除后仍可在已删除记录中查看。原内容、来源、引用、卡片关联和库存耗用均保留；已完成的删除不会自动撤销。"
          />
          <p v-if="busy || finished" class="qsl-text-sm" role="status">
            已处理 {{ results.length }} / {{ records.length }} 条 · 成功 {{ savedCount }} 条 · 失败
            {{ failedCount }} 条 · 结果未确认 {{ unknownCount }} 条 · 未处理
            {{ records.length - results.length }} 条<span v-if="stopRequested && busy">
              。正在等待当前记录结果，之后停止。</span
            >
          </p>
          <VAlert
            v-if="finished && (results.length !== records.length || savedCount !== results.length)"
            type="warning"
            :closable="false"
            description="本次处理已停止。请核对逐条结果和未处理的通联；结果未确认的记录可能已保存，应先刷新核对记录和审计。再次处理须重新读取并勾选，不会自动重发。"
          />
          <ul
            v-if="results.length"
            class="qsl-max-h-64 qsl-divide-y qsl-divide-gray-100 qsl-overflow-y-auto"
          >
            <li
              v-for="result in results"
              :key="result.qsoId"
              class="qsl-break-words qsl-py-2 qsl-text-sm"
            >
              <strong>{{ result.call }}</strong> · {{ result.message }}
              <p v-if="result.outcome !== 'saved'" class="qsl-text-xs qsl-text-gray-500">
                {{ result.qsoId }}
              </p>
            </li>
          </ul>
        </template>
      </template>
      <VAlert
        v-if="preparationError"
        type="error"
        :closable="false"
        :description="preparationError"
      />
    </div>
    <template #footer>
      <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
        <VButton v-if="mode === 'fill' && canEdit" :route="fillRoute">前往补空</VButton>
        <VButton
          v-else-if="records.length && !finished"
          :type="mode === 'delete' ? 'danger' : 'primary'"
          :disabled="!canSubmit"
          :loading="busy"
          @click="submit"
          >{{ mode === 'delete' ? '删除' : mode === 'overwrite' ? '确认覆盖' : '确认修改' }}
          {{ records.length }} 条通联</VButton
        >
        <VButton v-if="busy" type="secondary" :disabled="stopRequested" @click="close">
          {{ stopRequested ? '正在停止' : '停止后续操作' }}
        </VButton>
        <VButton v-else type="secondary" @click="close">关闭</VButton>
      </div>
    </template>
  </VModal>
</template>
