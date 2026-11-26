<script setup lang="ts">
import { Toast, VAlert, VButton, VCard } from '@halo-dev/components'
import { computed, onScopeDispose, ref, watch } from 'vue'
import type { CallsignInstance, RequestFailure } from '../api'
import { parcelApi, type AddParcelCards, type ParcelSummary } from '../parcel-api'
import {
  packingErrors,
  packingGroups,
  parcelCommandUncertain,
  type PackingGroupDraft,
} from '../parcel-packing'
import { writeFailure } from '../request-failure'
import { createSubmission } from '../submission'
import ParcelCardSelection from './ParcelCardSelection.vue'
const props = defineProps<{
  scopeId?: string
  parcel: ParcelSummary
  instances: CallsignInstance[]
  disabled: boolean
}>()
const emit = defineEmits<{
  saved: []
  reload: []
  frozen: [value: boolean]
  dirty: [value: boolean]
  busy: [value: boolean]
  'access-denied': [failure: RequestFailure]
}>()
const groups = ref<PackingGroupDraft[]>([])
const pending = ref<AddParcelCards>()
const uncertain = ref(false)
const saving = ref(false)
const checking = ref(false)
const error = ref('')
const submission = createSubmission()
const busy = computed(() => saving.value || checking.value)
watch(busy, (value) => emit('busy', value))
watch(
  () => !!pending.value,
  (value) => emit('frozen', value),
)
watch(
  () => !!pending.value || groups.value.some((group) => group.cards.length),
  (value) => emit('dirty', value),
)
onScopeDispose(() => {
  emit('busy', false)
  emit('dirty', false)
  emit('frozen', false)
})
function accessDenied(failure: RequestFailure) {
  if (pending.value) error.value = failure.message
  else emit('access-denied', failure)
}
async function save() {
  if (props.disabled || busy.value || !props.parcel.canManage) return
  if (!pending.value) {
    const errors = packingErrors(groups.value)
    if (errors.length) {
      error.value = errors.join(' ')
      return
    }
    const body = { version: props.parcel.version, groups: packingGroups(groups.value) }
    pending.value = { ...body, requestId: submission.forBody(body) }
  }
  saving.value = true
  error.value = ''
  try {
    await parcelApi.addCards(props.scopeId, props.parcel.parcelId, pending.value)
    pending.value = undefined
    groups.value = []
    Toast.success('卡片已追加到本包裹，原卡面、库存和已有确认组事实保留。')
    emit('saved')
  } catch (cause) {
    const failure = writeFailure(cause)
    error.value = failure.message
    uncertain.value = parcelCommandUncertain(uncertain.value, failure.status)
    if (!uncertain.value) {
      pending.value = undefined
      submission.reset()
    }
    if (failure.forbidden && !uncertain.value) emit('access-denied', failure)
  } finally {
    saving.value = false
  }
}
</script>
<template>
  <VCard title="向待投递包裹追加卡片"
    ><p class="qsl-text-xs qsl-text-gray-500">
      本次仅追加已制卡卡片。原组主呼号固定；已有非空组合可继续加入，新组合创建新组，空历史组不恢复。要修改已有组邮箱，请先取消本次追加并编辑收件资料。
    </p>
    <VAlert
      v-if="error"
      type="error"
      :closable="false"
      title="追加未完成，请核对"
      :description="error" /><VAlert
      v-if="pending"
      type="warning"
      :closable="false"
      title="追加卡片的结果尚未确认"
      description="已保留本次选择的卡片和收卡人资料。恢复操作后，请先核对本次结果，以免重复追加。"
  /></VCard>
  <ParcelCardSelection
    v-model="groups"
    :scope-id="scopeId"
    :instances="instances"
    :existing-groups="parcel.groups"
    :excluded-card-ids="parcel.groups.flatMap((group) => group.cardIds)"
    :disabled="disabled || saving || !!pending"
    @busy="checking = $event"
    @access-denied="accessDenied"
  />
  <div class="qsl-flex qsl-flex-wrap qsl-gap-3">
    <VButton type="secondary" :loading="saving" :disabled="disabled || busy" @click="save">{{
      pending ? '重试原追加请求' : '确认追加本次所选卡片'
    }}</VButton
    ><VButton :disabled="disabled || busy || !!pending" @click="emit('reload')"
      >重新读取包裹并保留本次选择</VButton
    >
  </div>
</template>
