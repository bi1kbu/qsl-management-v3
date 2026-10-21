<script setup lang="ts">
import { Toast, VAlert, VButton, VCard, VModal } from '@halo-dev/components'
import { computed, ref } from 'vue'
import type { CallsignInstance, RequestFailure } from '../api'
import { writeFailure } from '../api'
import { cardApi, type CardAction, type CardActions, type CardSummary } from '../card-api'
import { cardActionVisible } from '../card-presentation'
import { parcelApi } from '../parcel-api'
import { createSubmission } from '../submission'

const props = defineProps<{
  instance: CallsignInstance
  card: CardSummary
  actions: CardActions | undefined
  disabled: boolean
}>()
const emit = defineEmits<{
  refresh: [failure?: RequestFailure]
  busy: [value: boolean]
  'access-denied': [failure: RequestFailure]
}>()
const selected = ref<CardAction>()
const saving = ref(false)
const error = ref('')
const submission = createSubmission()
const choices = [
  {
    action: 'RETURN_TO_PRODUCTION',
    label: '退回制卡',
    description:
      '沿用这张卡进入待重新制卡。已入包时从包裹移出；单卡包退空后保留历史并终结。库存和 QSO 关联保持占用，更正后须重新人工确认完成。',
  },
  {
    action: 'RETURN_TO_CREATION',
    label: '退回创建阶段',
    description: '沿用这张卡回到创建阶段，库存和 QSO 关联保持占用。回到此阶段后才可单独办理释放。',
  },
  {
    action: 'RELEASE',
    label: '释放卡片',
    description:
      '结束这张卡的当前办理，释放一张库存占用并解除当前 QSO 关联。卡片内容和历史继续保留，此操作不能撤销。',
  },
  {
    action: 'SOFT_DELETE',
    label: '软删除卡片',
    description:
      '卡片将移至已软删除列表，本轮不提供恢复。未释放卡仍占用库存和 QSO 关联。仅未交付卡可逐级退回后释放；已投递卡保持冻结。软删除后不能编辑或完成制卡。',
  },
] satisfies { action: CardAction; label: string; description: string }[]
const visibleChoices = computed(() =>
  choices.filter((choice) =>
    cardActionVisible(props.instance.permissions, props.actions, choice.action, props.card.version),
  ),
)
const currentChoice = computed(() => choices.find((choice) => choice.action === selected.value))

async function run(action: CardAction) {
  if (
    props.disabled ||
    saving.value ||
    !cardActionVisible(props.instance.permissions, props.actions, action, props.card.version)
  )
    return
  saving.value = true
  emit('busy', true)
  error.value = ''
  let operationFailure: RequestFailure | undefined
  try {
    const callsignId = props.instance.callsignId
    const cardId = props.card.cardId
    const version = props.card.version
    const parcelId = props.actions?.parcelId
    if (action === 'RESUME_RETURN' && parcelId) {
      await parcelApi.resumeReturn(callsignId, parcelId)
    } else if (action === 'RETURN_TO_PRODUCTION' && parcelId) {
      const parcel = await parcelApi.status(callsignId, parcelId)
      const body = { version: parcel.version, cardId, cardVersion: version }
      await parcelApi.returnCard(callsignId, parcelId, {
        ...body,
        requestId: submission.forBody({ parcelId, ...body }),
      })
    } else if (action === 'RETURN_TO_PRODUCTION' || action === 'RETURN_TO_CREATION') {
      const body = { cardId, action, version }
      await cardApi.returnCard(
        callsignId,
        cardId,
        action === 'RETURN_TO_PRODUCTION' ? 'production' : 'creation',
        {
          version,
          requestId: submission.forBody(body),
        },
      )
    } else if (action === 'RELEASE') {
      await cardApi.release(callsignId, cardId, version)
    } else if (action === 'SOFT_DELETE') {
      await cardApi.softDelete(callsignId, cardId, version)
    } else {
      throw new Error('退回任务缺少包裹编号，请重新读取实际记录。')
    }
    selected.value = undefined
    submission.reset()
    Toast.success(action === 'RESUME_RETURN' ? '退回已继续完成。' : '卡片操作已完成。')
  } catch (cause) {
    const failure = writeFailure(cause)
    error.value = failure.message
    operationFailure = failure
    selected.value = undefined
    if (failure.forbidden) emit('access-denied', failure)
  } finally {
    // 无论写入响应是否送达都重读实际结果；持久退回任务由“继续退回”显式恢复。
    emit('refresh', operationFailure)
    saving.value = false
    emit('busy', false)
  }
}
</script>

<template>
  <VCard v-if="visibleChoices.length || actions?.returnPending || error" title="流程办理">
    <VAlert
      v-if="error"
      :closable="false"
      type="error"
      title="请核对实际操作结果"
      :description="error"
    />
    <VAlert
      v-if="actions?.returnPending"
      :closable="false"
      type="warning"
      title="退回未完成"
      description="卡片与包裹已锁定，请使用“继续退回”完成已有任务，不要重新打包或投递。"
    />
    <div class="qsl-mt-3 qsl-flex qsl-flex-wrap qsl-gap-2">
      <VButton
        v-for="choice in visibleChoices"
        :key="choice.action"
        :disabled="disabled || saving"
        @click="selected = choice.action"
        >{{ choice.label }}</VButton
      >
      <VButton
        v-if="cardActionVisible(instance.permissions, actions, 'RESUME_RETURN', card.version)"
        type="secondary"
        :disabled="disabled || saving"
        :loading="saving"
        @click="run('RESUME_RETURN')"
        >继续退回</VButton
      >
    </div>
  </VCard>
  <VModal
    v-if="currentChoice"
    :title="currentChoice.label"
    :width="540"
    :mount-to-body="true"
    :layer-closable="false"
    @close="!saving && (selected = undefined)"
  >
    <p class="qsl-mb-3 qsl-break-all qsl-text-sm">卡片：{{ card.cardId }}</p>
    <p class="qsl-text-sm qsl-text-gray-700">{{ currentChoice.description }}</p>
    <template #footer>
      <div class="qsl-flex qsl-gap-3">
        <VButton
          type="secondary"
          :disabled="disabled || saving"
          :loading="saving"
          @click="run(currentChoice.action)"
        >
          确认{{ currentChoice.label }}
        </VButton>
        <VButton :disabled="saving" @click="selected = undefined">取消</VButton>
      </div>
    </template>
  </VModal>
</template>
