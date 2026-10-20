<script setup lang="ts">
import {
  Toast,
  VAlert,
  VButton,
  VCard,
  VDescription,
  VDescriptionItem,
  VModal,
} from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { writeFailure, type CallsignInstance, type RequestFailure } from '../api'
import {
  cardApi,
  type Card,
  type CardSummary,
  type CardActions,
  type ProductionMethod,
} from '../card-api'
import {
  cardActionAllowed,
  cardStageText,
  cardSummary,
  productionMethodText,
} from '../card-presentation'
import AuditPendingNotice from '../components/AuditPendingNotice.vue'
import CardDelivery from '../components/CardDelivery.vue'
import CardLifecycleActions from '../components/CardLifecycleActions.vue'
import { cardListQuery } from '../card-navigation'
import QsoFacts from '../components/QsoFacts.vue'
import ImagePreview from '../components/ImagePreview.vue'
import RequestState from '../components/RequestState.vue'
import { displayInstant, displayTimeText } from '../time-display'
import { useScopedRequest } from '../use-scoped-request'
import { useTimeDisplay } from '../use-time-display'
import { useUnsavedForm } from '../use-unsaved-form'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const cardId = computed(() => String(route.params.cardId))
const content = useScopedRequest<Card>()
const status = useScopedRequest<CardSummary>()
const actions = useScopedRequest<CardActions>()
const lifecycleBusy = ref(false)
const deliveryRevision = ref(0)
const retrying = ref(false)
const completing = ref(false)
const confirmVisible = ref(false)
const method = ref<ProductionMethod | ''>('')
const error = ref('')
const needsReload = ref(false)
const busy = computed(() => retrying.value || completing.value || lifecycleBusy.value)
const loading = computed(
  () => content.loading.value || status.loading.value || actions.loading.value,
)
const canAct = computed(
  () =>
    props.instance.canWrite &&
    !!content.data.value &&
    !!status.data.value &&
    !!actions.data.value &&
    actions.data.value.version === content.data.value.version &&
    actions.data.value.version === status.data.value.version &&
    !needsReload.value &&
    !busy.value &&
    !loading.value,
)
const { timeZone } = useTimeDisplay()
useUnsavedForm(ref(false), busy)

function accept(card: Card) {
  content.data.value = card
  status.data.value = cardSummary(card)
  needsReload.value = false
  deliveryRevision.value++
}

const loadActions = () =>
  actions.run(() => cardApi.actions(props.instance.callsignId, cardId.value))
const loadStatus = () =>
  status.run(() => cardApi.cardStatus(props.instance.callsignId, cardId.value))
const load = async () => {
  confirmVisible.value = false
  error.value = ''
  content.clear()
  actions.clear()
  const currentStatus = await loadStatus()
  if (currentStatus) {
    const result = await content.run(() => cardApi.card(props.instance.callsignId, cardId.value))
    if (result) accept(result)
    await loadActions()
  }
}
async function refreshLifecycle(failure?: RequestFailure) {
  await load()
  if (failure) error.value = failure.message
}
watch(cardId, load, { immediate: true })
watch([content.failure, status.failure, actions.failure], (values) => {
  for (const value of values) {
    if (value?.forbidden) emit('access-denied', value)
  }
})

async function retryAudit() {
  if (busy.value || loading.value || !props.instance.canWrite) return
  retrying.value = true
  error.value = ''
  try {
    status.data.value = await cardApi.retryCardAudit(props.instance.callsignId, cardId.value)
    Toast.success('审计已补记。')
    const result = await content.run(() => cardApi.card(props.instance.callsignId, cardId.value))
    if (result) accept(result)
    await loadActions()
  } catch (cause) {
    const failure = writeFailure(cause)
    error.value = failure.message
    needsReload.value = true
    if (failure.forbidden) emit('access-denied', failure)
  } finally {
    retrying.value = false
  }
}

function openConfirmation() {
  if (
    !canAct.value ||
    !cardActionAllowed(actions.data.value, 'COMPLETE', status.data.value?.version)
  )
    return
  method.value = ''
  confirmVisible.value = true
}

async function complete() {
  if (
    !canAct.value ||
    !cardActionAllowed(actions.data.value, 'COMPLETE', status.data.value?.version) ||
    !method.value ||
    !content.data.value
  )
    return
  completing.value = true
  error.value = ''
  try {
    accept(
      await cardApi.completeCard(props.instance.callsignId, cardId.value, {
        version: content.data.value.version,
        method: method.value,
      }),
    )
    confirmVisible.value = false
    await loadActions()
    Toast.success('已确认完成制卡。')
  } catch (cause) {
    const failure = writeFailure(cause)
    error.value =
      failure.status === 409
        ? `${failure.message} 当前核对内容已保留，请重新读取后再核对。`
        : failure.message
    needsReload.value = true
    confirmVisible.value = false
    if (failure.forbidden) emit('access-denied', failure)
    else if (failure.status === undefined || failure.status >= 500) await loadStatus()
  } finally {
    completing.value = false
  }
}
</script>

<template>
  <div class="qsl-space-y-4">
    <RequestState :loading="status.loading.value" :failure="status.failure.value" @retry="load" />
    <VAlert
      v-if="error"
      :closable="false"
      type="error"
      title="请核对操作结果"
      :description="error"
      role="alert"
    >
      <template #actions>
        <VButton :disabled="busy || loading" @click="load">重新读取并核对</VButton>
      </template>
    </VAlert>
    <template v-if="status.data.value">
      <AuditPendingNotice
        :pending="status.data.value.auditPending"
        :retrying="retrying"
        :can-retry="instance.canWrite && !completing && !loading"
        @retry="retryAudit"
      />
      <VCard title="卡片状态">
        <VDescription>
          <VDescriptionItem label="卡片编号" :content="cardId" />
          <VDescriptionItem label="卡款" :content="status.data.value.designName" />
          <VDescriptionItem label="状态" :content="cardStageText(status.data.value)" />
          <VDescriptionItem
            label="软删除"
            :content="status.data.value.deleted ? '是；未释放时仍占用库存及 QSO' : '否'"
          />
          <VDescriptionItem label="批次 ID" :content="status.data.value.batchId" />
          <VDescriptionItem
            label="创建"
            :content="`${status.data.value.createdBy} · ${displayTimeText(displayInstant(status.data.value.createdAt, timeZone))}`"
          />
          <VDescriptionItem
            label="最近业务修改"
            :content="`${status.data.value.updatedBy} · ${displayTimeText(displayInstant(status.data.value.updatedAt, timeZone))}`"
          />
          <template v-if="status.data.value.production">
            <VDescriptionItem
              label="最近一次制作方式"
              :content="productionMethodText(status.data.value.production.method)"
            />
            <VDescriptionItem label="确认人" :content="status.data.value.production.actor" />
            <VDescriptionItem
              label="最近一次确认完成时间"
              :content="displayTimeText(displayInstant(status.data.value.production.at, timeZone))"
            />
          </template>
        </VDescription>
      </VCard>
    </template>
    <RequestState :loading="content.loading.value" :failure="content.failure.value" @retry="load" />
    <template v-if="content.data.value">
      <VAlert
        v-if="needsReload"
        :closable="false"
        type="warning"
        title="以下仍是上次核对的卡片内容"
        description="请重新读取实际记录后再核对；当前不允许继续编辑或确认完成制卡。"
      />
      <VAlert
        v-else-if="!instance.canWrite"
        :closable="false"
        type="info"
        title="当前实例只读"
        description="可以查看卡片内容，不能编辑或确认完成制卡。"
      />
      <VCard v-if="content.data.value.release || content.data.value.deletion" title="办理历史">
        <VDescription>
          <VDescriptionItem
            v-if="content.data.value.release"
            label="释放"
            :content="`${content.data.value.release.actor} · ${displayTimeText(displayInstant(content.data.value.release.at, timeZone))}`"
          />
          <VDescriptionItem
            v-if="content.data.value.deletion"
            label="软删除"
            :content="`${content.data.value.deletion.actor} · ${displayTimeText(displayInstant(content.data.value.deletion.at, timeZone))}`"
          />
        </VDescription>
      </VCard>
      <VCard title="卡款图片快照">
        <ImagePreview
          :image="content.data.value.image"
          :alt="`${content.data.value.designName} · 卡片图片`"
        />
        <p
          v-if="content.data.value.image"
          class="qsl-mt-3 qsl-break-all qsl-text-xs qsl-text-gray-500"
        >
          保存的图片路径：{{ content.data.value.image.path }}
        </p>
      </VCard>
      <p class="qsl-text-xs qsl-text-gray-500">
        以下是这张卡独立保存的制卡内容，更正不回写原始通联。查看不会再次占用库存，也不会标记完成制卡。
      </p>
      <VCard
        v-for="qso in content.data.value.qsoSnapshots"
        :key="qso.qsoId"
        :title="`通联内容 · ${qso.call}`"
      >
        <QsoFacts :qso="qso" />
        <VDescription>
          <VDescriptionItem label="原始 QSO ID" :content="qso.qsoId" />
          <VDescriptionItem label="活动 ID" :content="qso.activityId" />
        </VDescription>
      </VCard>
      <div
        v-if="
          instance.canWrite &&
          (cardActionAllowed(actions.data.value, 'COMPLETE', status.data.value?.version) ||
            cardActionAllowed(actions.data.value, 'EDIT', status.data.value?.version))
        "
        class="qsl-flex qsl-flex-wrap qsl-gap-3"
      >
        <VButton
          v-if="cardActionAllowed(actions.data.value, 'COMPLETE', status.data.value?.version)"
          type="secondary"
          :disabled="!canAct"
          @click="openConfirmation"
          >确认完成制卡</VButton
        >
        <VButton
          v-if="cardActionAllowed(actions.data.value, 'EDIT', status.data.value?.version)"
          :disabled="!canAct"
          :route="{
            name: 'QslCardEdit',
            params: { cardId },
            query: { callsignId: instance.callsignId, ...cardListQuery(route.query) },
          }"
          >编辑卡片内容</VButton
        >
      </div>
      <p v-else-if="status.data.value?.stage === 'MADE'" class="qsl-text-xs qsl-text-gray-500">
        已确认完成制卡，当前内容只读。
      </p>
    </template>
    <VCard
      v-if="
        status.data.value &&
        (actions.loading.value ||
          actions.failure.value ||
          actions.data.value?.blocking ||
          (actions.data.value && actions.data.value.version !== status.data.value.version))
      "
      title="可用操作"
    >
      <RequestState
        :loading="actions.loading.value"
        :failure="actions.failure.value"
        @retry="loadActions"
      />
      <VAlert
        v-if="actions.data.value && actions.data.value.version !== status.data.value.version"
        :closable="false"
        type="warning"
        title="卡片状态已变化"
        description="请重新读取并核对当前卡片后再操作。"
      >
        <template #actions
          ><VButton :disabled="busy || loading" @click="load">重新读取并核对</VButton></template
        >
      </VAlert>
      <p v-if="actions.data.value?.blocking" class="qsl-text-sm qsl-text-gray-600">
        {{ actions.data.value.blocking }}
      </p>
    </VCard>
    <CardLifecycleActions
      v-if="status.data.value"
      :instance="instance"
      :card="status.data.value"
      :actions="actions.data.value"
      :disabled="
        !instance.canWrite ||
        busy ||
        loading ||
        needsReload ||
        actions.data.value?.version !== status.data.value.version
      "
      @refresh="refreshLifecycle"
      @busy="lifecycleBusy = $event"
      @access-denied="emit('access-denied', $event)"
    />
    <CardDelivery
      v-if="status.data.value"
      :instance="instance"
      :card="status.data.value"
      :actions="actions.data.value"
      :refresh-token="deliveryRevision"
      :disabled="!canAct"
      @access-denied="emit('access-denied', $event)"
    />
    <VButton
      :disabled="busy"
      :route="{
        name: 'QslCardRecords',
        query: { callsignId: instance.callsignId, ...cardListQuery(route.query) },
      }"
      >返回卡片记录</VButton
    >
    <VModal
      v-if="confirmVisible && content.data.value"
      title="确认完成制卡"
      :width="540"
      :mount-to-body="true"
      :layer-closable="false"
      @close="!busy && (confirmVisible = false)"
    >
      <div class="qsl-space-y-4">
        <p class="qsl-text-sm qsl-text-gray-700">
          请先核对本页内容并完成实物制作。确认后卡片记为已制卡，当前内容变为只读；不会再次占用库存。
        </p>
        <p class="qsl-break-all qsl-text-xs qsl-text-gray-500">{{ content.data.value.cardId }}</p>
        <FormKit
          v-model="method"
          type="select"
          label="实际制作方式 *"
          placeholder="请选择制作方式"
          :options="[
            { label: '手写', value: 'HANDWRITTEN' },
            { label: '外部打印', value: 'EXTERNAL_PRINT' },
          ]"
          :disabled="busy"
          :delay="0"
          help="按已完成的实际制作方式选择。"
        />
      </div>
      <template #footer>
        <div class="qsl-flex qsl-gap-3">
          <VButton
            type="secondary"
            :loading="completing"
            :disabled="!method || !canAct"
            @click="complete"
            >已制作，确认完成</VButton
          >
          <VButton :disabled="busy" @click="confirmVisible = false">取消</VButton>
        </div>
      </template>
    </VModal>
  </div>
</template>
