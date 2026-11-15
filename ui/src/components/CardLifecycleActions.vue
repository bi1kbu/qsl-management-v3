<script setup lang="ts">
import { Toast, VAlert, VButton, VCard, VModal } from '@halo-dev/components'
import { computed, nextTick, ref } from 'vue'
import type { CallsignInstance, RequestFailure } from '../api'
import { writeFailure } from '../api'
import { cardApi, type CardAction, type CardActions, type CardSummary } from '../card-api'
import { cardActionVisible } from '../card-presentation'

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
const visible = ref(false)
const saving = ref(false)
const reason = ref('')
const error = ref('')
const choices = [
  {
    action: 'VOID',
    label: '作废卡片',
    description:
      '保留这张实物的耗用、卡面及投递／收件确认历史，结束当前QSO、眼球来源和来物关联。已确认的邮寄卡无需取回，也可作废后另制新卡补寄；新卡另占库存，不自动建卡或转移来物关联。本轮不能恢复作废。',
  },
  {
    action: 'RELEASE',
    label: '释放未制卡卡片',
    description:
      '结束当前办理，归还一张尚未实际制作的空白库存并结束当前关联；卡片内容和历史保留，不能撤销。',
  },
  {
    action: 'SOFT_DELETE',
    label: '软删除卡片',
    description: '从正常列表隐藏，保留历史。软删除本身不释放库存、不结束当前关联。',
  },
] satisfies { action: CardAction; label: string; description: string }[]
const visibleChoices = computed(() =>
  choices.filter((choice) =>
    cardActionVisible(props.instance.permissions, props.actions, choice.action, props.card.version),
  ),
)
const choice = computed(() => choices.find((item) => item.action === selected.value))

function open(action: CardAction) {
  selected.value = action
  reason.value = ''
  visible.value = true
}
async function run() {
  const action = selected.value
  if (
    !action ||
    props.disabled ||
    saving.value ||
    !cardActionVisible(props.instance.permissions, props.actions, action, props.card.version) ||
    (action === 'VOID' && !reason.value.trim())
  )
    return
  saving.value = true
  emit('busy', true)
  error.value = ''
  let failure: RequestFailure | undefined
  try {
    const { callsignId } = props.instance
    const { cardId, version } = props.card
    if (action === 'VOID')
      await cardApi.voidCard(callsignId, cardId, { version, reason: reason.value })
    else if (action === 'RELEASE') await cardApi.release(callsignId, cardId, version)
    else await cardApi.softDelete(callsignId, cardId, version)
    Toast.success('卡片操作已完成。')
  } catch (cause) {
    failure = writeFailure(cause)
    error.value = failure.message
  } finally {
    visible.value = false
    await nextTick()
    selected.value = undefined
    if (failure?.forbidden) emit('access-denied', failure)
    else emit('refresh', failure)
    saving.value = false
    emit('busy', false)
  }
}
</script>

<template>
  <div>
    <VCard v-if="visibleChoices.length || actions?.operationPending || error" title="流程办理">
      <VAlert
        v-if="error"
        :closable="false"
        type="error"
        title="请核对实际操作结果"
        :description="error"
      />
      <VAlert
        v-if="actions?.operationPending"
        :closable="false"
        type="warning"
        title="包裹审计待完成"
        description="请到当前包裹补记已有操作审计，完成后再继续办理。"
      />
      <div class="qsl-mt-3 qsl-flex qsl-flex-wrap qsl-gap-2">
        <VButton
          v-for="item in visibleChoices"
          :key="item.action"
          type="danger"
          :disabled="disabled || saving"
          @click="open(item.action)"
          >{{ item.label }}</VButton
        >
      </div>
    </VCard>
    <VModal
      v-model:visible="visible"
      :title="choice?.label || '卡片操作'"
      :width="540"
      :mount-to-body="true"
      :layer-closable="false"
      @close="!saving && (selected = undefined)"
    >
      <!-- Halo滚动容器会移动直接子节点，动态内容保留在同一个根节点内。 -->
      <div>
        <p class="qsl-mb-3 qsl-break-all qsl-text-sm">卡片：{{ card.cardId }}</p>
        <p class="qsl-mb-3 qsl-text-sm qsl-text-gray-700">{{ choice?.description }}</p>
        <FormKit
          v-if="selected === 'VOID'"
          v-model="reason"
          type="textarea"
          label="作废原因"
          validation="required|length:1,2000"
          :disabled="saving"
        />
      </div>
      <template #footer>
        <div class="qsl-flex qsl-gap-3">
          <VButton
            type="danger"
            :disabled="disabled || saving || (selected === 'VOID' && !reason.trim())"
            :loading="saving"
            @click="run"
            >确认{{ choice?.label }}</VButton
          >
          <VButton :disabled="saving" @click="visible = false">取消</VButton>
        </div>
      </template>
    </VModal>
  </div>
</template>
