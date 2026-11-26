<script setup lang="ts">
import { Dialog, Toast, VAlert, VButton } from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import type { CallsignInstance, Qso, RequestFailure } from '../api'
import { qsoQueryApi } from '../qso-query-api'
import { writeFailure } from '../request-failure'
import ActivityPicker from './ActivityPicker.vue'

const props = defineProps<{ instance: CallsignInstance; qso: Qso }>()
const emit = defineEmits<{
  updated: [qso: Qso]
  'access-denied': [failure: RequestFailure]
  refresh: []
}>()
const activityId = ref('')
const activityName = ref('')
const busy = ref(false)
const error = ref<RequestFailure>()
const canChangeActivity = computed(
  () => props.instance.permissions.p02Operate && !props.instance.blocked && !props.qso.deleted,
)
const canAllowCard = computed(
  () => props.instance.permissions.p03Manage && !props.instance.blocked && !props.qso.deleted,
)
const canDelete = computed(
  () => props.instance.permissions.p02Manage && !props.instance.blocked && !props.qso.deleted,
)

watch(
  () => [props.instance.callsignId, props.qso.activityId] as const,
  ([, currentActivityId]) => {
    activityId.value = currentActivityId
    activityName.value = props.qso.activityName ?? ''
  },
  { immediate: true },
)

function confirmChangeActivity() {
  if (
    !canChangeActivity.value ||
    busy.value ||
    !activityId.value ||
    activityId.value === props.qso.activityId
  )
    return
  Dialog.warning({
    title: '调整这条通联的所属活动？',
    description: `将通联关联到「${activityName.value || activityId.value}」，并更新活动名称；只更新关联与名称，保持 QSO 事实和卡片快照。`,
    confirmText: '确认调整活动',
    cancelText: '继续核对',
    showCancel: true,
    onConfirm: changeActivity,
  })
}

async function changeActivity() {
  if (
    !canChangeActivity.value ||
    busy.value ||
    !activityId.value ||
    activityId.value === props.qso.activityId
  )
    return
  error.value = undefined
  busy.value = true
  try {
    emit(
      'updated',
      await qsoQueryApi.changeActivity(props.instance.callsignId, props.qso, activityId.value),
    )
    Toast.success('通联活动已调整。')
  } catch (cause) {
    error.value = writeFailure(cause)
    if (error.value.forbidden) emit('access-denied', error.value)
  } finally {
    busy.value = false
  }
}

function confirmAllowCard() {
  if (!canAllowCard.value || busy.value) return
  if (props.qso.cardSuppressionPending) return allowCard()
  Dialog.warning({
    title: '取消这条通联的“暂不发纸质卡”？',
    description:
      '取消后，此通联可以按正常规则申请或创建纸质QSL卡片。此操作不会自动创建卡片或扣除库存。',
    confirmText: '恢复纸质发卡资格',
    confirmType: 'secondary',
    cancelText: '取消',
    showCancel: true,
    onConfirm: allowCard,
  })
}

async function allowCard() {
  if (!canAllowCard.value || busy.value) return
  busy.value = true
  error.value = undefined
  try {
    emit('updated', await qsoQueryApi.allowCard(props.instance.callsignId, props.qso))
    Toast.success('已恢复纸质发卡资格。')
  } catch (cause) {
    error.value = writeFailure(cause)
    if (error.value.forbidden) emit('access-denied', error.value)
  } finally {
    busy.value = false
  }
}

function confirmDelete() {
  if (!canDelete.value || busy.value || props.qso.auditPending || props.qso.referencePending) return
  Dialog.warning({
    title: '软删除这条通联？',
    description:
      '记录将从普通查询中隐藏，仍可在已删除记录中查看。软删除不会释放库存、删除卡片或解除通联与卡片的关联。',
    confirmText: '软删除通联',
    confirmType: 'danger',
    cancelText: '取消',
    showCancel: true,
    onConfirm: deleteQso,
  })
}

async function deleteQso() {
  busy.value = true
  error.value = undefined
  try {
    emit('updated', await qsoQueryApi.softDelete(props.instance.callsignId, props.qso))
    Toast.success('通联已软删除；库存与卡片关联保持不变。')
  } catch (cause) {
    error.value = writeFailure(cause)
    if (error.value.forbidden) emit('access-denied', error.value)
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <div class="qsl-space-y-3">
    <VAlert
      v-if="instance.blocked"
      :closable="false"
      type="warning"
      title="实例已封锁"
      description="当前实例暂停业务写入；通联仍可查看。"
    />
    <VAlert
      v-if="!instance.permissions.p02Operate && !instance.permissions.p02Manage"
      :closable="false"
      type="info"
      title="通联资料为只读"
      description="可以查看通联，不能调整活动或软删除。"
    />
    <VAlert
      v-if="qso.cardSuppressed || qso.cardSuppressionPending"
      :closable="false"
      type="warning"
      :title="qso.cardSuppressionPending ? '恢复纸质发卡资格尚待完成' : '此通联暂不发纸质卡'"
      description="此通联暂不能申请或新建纸质QSL卡片，不占用纸质库存；由卡片业务管理人员明确恢复后才可办理。电子卡可照常办理。"
    >
      <template v-if="canAllowCard" #actions>
        <VButton
          type="secondary"
          :loading="busy"
          :disabled="
            busy || qso.referencePending || (qso.auditPending && !qso.cardSuppressionPending)
          "
          @click="confirmAllowCard"
          >{{ qso.cardSuppressionPending ? '继续完成恢复' : '恢复纸质发卡资格' }}</VButton
        >
      </template>
    </VAlert>
    <VAlert
      v-if="qso.deleted"
      :closable="false"
      type="warning"
      title="此通联已软删除"
      description="记录仅供查看，不能编辑、建卡或调整活动。软删除不会释放库存或删除既有卡片。"
    />
    <VAlert
      v-if="qso.auditPending || qso.referencePending"
      :closable="false"
      type="warning"
      title="当前记录存在待补事项"
      description="待补记完成前不能软删除通联。"
    />
    <VAlert
      v-if="error"
      :closable="false"
      type="error"
      title="操作未完成"
      :description="error.message"
      role="alert"
    >
      <template #actions>
        <VButton :disabled="busy" @click="$emit('refresh')">重新读取通联版本</VButton>
      </template>
    </VAlert>
    <template v-if="!qso.deleted">
      <div v-if="canChangeActivity" class="qsl-flex qsl-flex-wrap qsl-items-end qsl-gap-3">
        <div>
          <p class="qsl-mb-1 qsl-text-sm qsl-font-medium">调整所属活动</p>
          <ActivityPicker
            :callsign-id="instance.callsignId"
            :selected-id="activityId"
            :selected-name="activityName"
            button-label="选择目标活动"
            title="选择调整后的活动"
            :disabled="busy || qso.auditPending || qso.referencePending"
            @select="activityId = $event"
            @select-name="activityName = $event"
            @access-denied="emit('access-denied', $event)"
          />
        </div>
        <VButton
          type="secondary"
          :loading="busy"
          :disabled="
            busy ||
            !activityId ||
            activityId === qso.activityId ||
            qso.auditPending ||
            qso.referencePending
          "
          @click="confirmChangeActivity"
          >保存活动调整</VButton
        >
      </div>
      <p v-if="canChangeActivity" class="qsl-text-xs qsl-text-gray-500">
        只更新通联关联与活动名称，保持 QSO 事实和卡片快照。
      </p>
      <VButton
        v-if="canDelete"
        type="danger"
        :loading="busy"
        :disabled="busy || qso.auditPending || qso.referencePending"
        @click="confirmDelete"
        >软删除通联</VButton
      >
    </template>
  </div>
</template>
