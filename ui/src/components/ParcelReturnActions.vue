<script setup lang="ts">
import { Toast, VAlert, VButton, VCard, VModal } from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import { writeFailure, type CallsignInstance, type RequestFailure } from '../api'
import { cardApi, type CardActions } from '../card-api'
import { parcelApi, type ParcelSummary } from '../parcel-api'
import { parcelReturnPending } from '../parcel-presentation'
import { createSubmission } from '../submission'
import { useScopedRequest } from '../use-scoped-request'
import RequestState from './RequestState.vue'

const props = defineProps<{
  instance: CallsignInstance
  parcel: ParcelSummary
  disabled: boolean
}>()
const emit = defineEmits<{
  refresh: [failure?: RequestFailure]
  busy: [value: boolean]
  'access-denied': [failure: RequestFailure]
}>()
const actions = useScopedRequest<CardActions[]>()
const selected = ref<string>()
const saving = ref(false)
const error = ref('')
const submission = createSubmission()
const cardIds = computed(() => [
  ...new Set([
    ...props.parcel.groups.flatMap((group) => group.cardIds),
    ...(props.parcel.returnTask ? [props.parcel.returnTask.cardId] : []),
  ]),
])
const load = () =>
  actions.run(() =>
    Promise.all(cardIds.value.map((cardId) => cardApi.actions(props.instance.callsignId, cardId))),
  )
watch(() => [props.parcel.parcelId, props.parcel.version], load, { immediate: true })
watch(actions.failure, (failure) => {
  if (failure?.forbidden) emit('access-denied', failure)
})
const returnable = computed(() =>
  props.instance.permissions.p03Operate
    ? (actions.data.value?.filter(
        (card) =>
          card.parcelId === props.parcel.parcelId && card.allowed.includes('RETURN_TO_PRODUCTION'),
      ) ?? [])
    : [],
)
const resumable = computed(
  () =>
    props.instance.permissions.p03Operate &&
    actions.data.value?.some(
      (card) => card.parcelId === props.parcel.parcelId && card.allowed.includes('RESUME_RETURN'),
    ),
)

const selectedCard = computed(() => returnable.value.find((card) => card.cardId === selected.value))

async function run(resume = false) {
  if (
    props.disabled ||
    saving.value ||
    actions.loading.value ||
    !props.instance.permissions.p03Operate
  )
    return
  const card = selectedCard.value
  if (resume ? !resumable.value : !card) return
  saving.value = true
  emit('busy', true)
  error.value = ''
  let operationFailure: RequestFailure | undefined
  try {
    if (resume) {
      await parcelApi.resumeReturn(props.instance.callsignId, props.parcel.parcelId)
    } else if (card) {
      const body = {
        version: props.parcel.version,
        cardId: card.cardId,
        cardVersion: card.version,
      }
      await parcelApi.returnCard(props.instance.callsignId, props.parcel.parcelId, {
        ...body,
        requestId: submission.forBody({ parcelId: props.parcel.parcelId, ...body }),
      })
    }
    submission.reset()
    Toast.success('卡片已退回制卡。')
  } catch (cause) {
    const failure = writeFailure(cause)
    error.value = failure.message
    operationFailure = failure
    if (failure.forbidden) emit('access-denied', failure)
  } finally {
    selected.value = undefined
    emit('refresh', operationFailure)
    saving.value = false
    emit('busy', false)
  }
}
</script>

<template>
  <VCard v-if="!parcel.dispatch || error" title="卡片退回">
    <RequestState :loading="actions.loading.value" :failure="actions.failure.value" @retry="load" />
    <VAlert
      v-if="error"
      :closable="false"
      type="error"
      title="请核对实际操作结果"
      :description="error"
    />
    <VAlert
      v-if="parcelReturnPending(parcel)"
      :closable="false"
      type="warning"
      title="退回未完成"
      description="包裹与卡片已锁定。请继续已有退回任务，完成前不能编辑、投递或打包。"
    />
    <p v-else-if="parcel.terminated" class="qsl-text-sm qsl-text-gray-600">
      此包裹已退空并终结，保留寄送快照和退回历史。
    </p>
    <p
      v-if="
        !actions.loading.value &&
        !actions.failure.value &&
        !returnable.length &&
        !resumable &&
        !parcel.terminated &&
        !parcelReturnPending(parcel)
      "
      class="qsl-text-sm qsl-text-gray-600"
    >
      当前没有可办理的退回动作。
    </p>
    <div class="qsl-mt-3 qsl-flex qsl-flex-wrap qsl-gap-2">
      <VButton
        v-for="card in returnable"
        :key="card.cardId"
        :disabled="disabled || saving"
        @click="selected = card.cardId"
        >退回制卡 · {{ card.cardId }}</VButton
      >
      <VButton
        v-if="resumable"
        type="secondary"
        :disabled="disabled || saving"
        :loading="saving"
        @click="run(true)"
        >继续退回</VButton
      >
    </div>
  </VCard>
  <VModal
    v-if="selectedCard"
    title="将卡片退回制卡"
    :width="540"
    :mount-to-body="true"
    :layer-closable="false"
    @close="!saving && (selected = undefined)"
  >
    <p class="qsl-mb-3 qsl-break-all qsl-text-sm">卡片：{{ selectedCard.cardId }}</p>
    <p class="qsl-text-sm qsl-text-gray-700">
      此卡将移出本包裹并进入待重新制卡。库存和 QSO
      关联保持占用，更正后须重新人工确认完成。单卡包退空后保留历史并终结，不能再次投递或装卡。
    </p>
    <template #footer>
      <div class="qsl-flex qsl-gap-3">
        <VButton type="secondary" :disabled="disabled || saving" :loading="saving" @click="run()"
          >确认退回制卡</VButton
        >
        <VButton :disabled="saving" @click="selected = undefined">取消</VButton>
      </div>
    </template>
  </VModal>
</template>
