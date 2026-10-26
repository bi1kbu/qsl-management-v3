<script setup lang="ts">
import { Dialog, Toast, VAlert, VButton, VEmpty, VModal } from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import { writeFailure, type CallsignInstance, type RequestFailure } from '../api'
import { cardApi, type CardDesignOrder } from '../card-api'
import AuditPendingNotice from './AuditPendingNotice.vue'
import RequestState from './RequestState.vue'
import { useScopedRequest } from '../use-scoped-request'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{
  close: []
  saved: []
  state: [dirty: boolean, busy: boolean]
  'access-denied': [failure: RequestFailure]
}>()
const order = useScopedRequest<CardDesignOrder>()
const draft = ref<string[]>([])
const dragging = ref('')
const hovering = ref('')
const saving = ref(false)
const retrying = ref(false)
const error = ref('')
const busy = computed(() => saving.value || retrying.value)
const canReorder = computed(() => props.instance.permissions.p03Operate && !props.instance.blocked)
const dirty = computed(() =>
  Boolean(
    order.data.value &&
    JSON.stringify(draft.value) !==
      JSON.stringify(order.data.value.items.map((item) => item.cardDesignId)),
  ),
)
const items = computed(() => {
  const byId = new Map(order.data.value?.items.map((item) => [item.cardDesignId, item]) || [])
  return draft.value.flatMap((id) => {
    const item = byId.get(id)
    return item ? [item] : []
  })
})
watch([dirty, busy], ([isDirty, isBusy]) => emit('state', isDirty, isBusy), { immediate: true })
watch(order.failure, (value) => {
  if (value?.forbidden) emit('access-denied', value)
})

async function load() {
  const result = await order.run(() => cardApi.designOrder(props.instance.callsignId))
  if (result) {
    draft.value = result.items.map((item) => item.cardDesignId)
    error.value = ''
    emit('saved')
  }
}
void load()

function move(id: string, targetId: string) {
  if (busy.value || !canReorder.value || order.data.value?.auditPending || id === targetId) return
  const from = draft.value.indexOf(id)
  const to = draft.value.indexOf(targetId)
  if (from < 0 || to < 0) return
  const next = [...draft.value]
  next.splice(from, 1)
  next.splice(to, 0, id)
  draft.value = next
}

function moveBy(id: string, offset: number) {
  const index = draft.value.indexOf(id)
  const target = draft.value[index + offset]
  if (target) move(id, target)
}

function dragStart(event: DragEvent, id: string) {
  if (busy.value || !canReorder.value || order.data.value?.auditPending) {
    event.preventDefault()
    return
  }
  dragging.value = id
  event.dataTransfer?.setData('text/plain', id)
  if (event.dataTransfer) event.dataTransfer.effectAllowed = 'move'
}

function drop(event: DragEvent, targetId: string) {
  const id = dragging.value || event.dataTransfer?.getData('text/plain') || ''
  dragging.value = ''
  hovering.value = ''
  if (id) move(id, targetId)
}

function dragEnd() {
  dragging.value = ''
  hovering.value = ''
}

async function save() {
  const current = order.data.value
  if (!current || !dirty.value || busy.value || current.auditPending || !canReorder.value) return
  saving.value = true
  error.value = ''
  try {
    const result = await cardApi.updateDesignOrder(props.instance.callsignId, {
      version: current.version,
      designIds: [...draft.value],
    })
    order.data.value = result
    draft.value = result.items.map((item) => item.cardDesignId)
    emit('saved')
    Toast.success(result.auditPending ? '顺序已保存，审计待补记。' : '卡款顺序已保存。')
  } catch (cause) {
    const failure = writeFailure(cause)
    error.value = failure.message
    if (failure.forbidden) emit('access-denied', failure)
  } finally {
    saving.value = false
  }
}

async function retryAudit() {
  if (!order.data.value?.auditPending || busy.value || !props.instance.permissions.p03AuditRecovery)
    return
  retrying.value = true
  error.value = ''
  try {
    const result = await cardApi.retryDesignOrderAudit(props.instance.callsignId)
    order.data.value = result
    draft.value = result.items.map((item) => item.cardDesignId)
    emit('saved')
    Toast.success('顺序审计已补记。')
  } catch (cause) {
    const failure = writeFailure(cause)
    error.value = failure.message
    if (failure.forbidden) emit('access-denied', failure)
  } finally {
    retrying.value = false
  }
}

function reload() {
  if (busy.value || order.loading.value) return
  if (!dirty.value) {
    void load()
    return
  }
  Dialog.warning({
    title: '放弃当前排序并重新加载？',
    description: '将读取当前卡款清单和顺序，未保存的拖拽结果会丢失。',
    confirmText: '放弃并重新加载',
    cancelText: '继续调整',
    showCancel: true,
    onConfirm: load,
  })
}

function close() {
  if (busy.value) return
  if (!dirty.value) {
    emit('close')
    return
  }
  Dialog.warning({
    title: '放弃尚未保存的卡款顺序？',
    description: '关闭窗口后将丢失本次拖拽结果。',
    confirmText: '放弃并关闭',
    cancelText: '继续调整',
    showCancel: true,
    onConfirm: () => emit('close'),
  })
}
</script>

<template>
  <VModal
    title="调整卡款顺序"
    :width="700"
    :mount-to-body="true"
    :layer-closable="false"
    @close="close"
  >
    <div class="qsl-space-y-4">
      <p class="qsl-text-sm qsl-text-gray-600">
        本实例全部未删除卡款一起排序，包含已下架卡款。拖动行调整顺序，也可用上移、下移按钮；新建卡款默认追加末尾。
      </p>
      <VAlert
        v-if="!canReorder"
        :closable="false"
        type="info"
        title="当前仅可查看顺序"
        description="实例封锁期间暂停调整；如有待补审计，可在下方补记。"
      />
      <RequestState :loading="order.loading.value" :failure="order.failure.value" @retry="load" />
      <VAlert
        v-if="error"
        :closable="false"
        type="error"
        title="请核对排序结果"
        :description="error"
        role="alert"
      />
      <AuditPendingNotice
        :pending="Boolean(order.data.value?.auditPending)"
        :retrying="retrying"
        :can-retry="instance.permissions.p03AuditRecovery && !busy"
        @retry="retryAudit"
      />
      <template v-if="order.data.value">
        <VEmpty v-if="!items.length" title="尚无卡款" message="先新建卡款，再调整顺序。" />
        <ol
          v-else
          class="qsl-divide-y qsl-divide-gray-100 qsl-rounded qsl-border qsl-border-gray-200"
        >
          <li
            v-for="(item, index) in items"
            :key="item.cardDesignId"
            :draggable="canReorder && !busy && !order.data.value.auditPending"
            class="qsl-flex qsl-items-center qsl-gap-3 qsl-p-3"
            :class="{
              'qsl-bg-gray-50': hovering === item.cardDesignId && dragging !== item.cardDesignId,
            }"
            @dragstart="dragStart($event, item.cardDesignId)"
            @dragend="dragEnd"
            @dragenter="hovering = item.cardDesignId"
            @dragover.prevent
            @drop.prevent="drop($event, item.cardDesignId)"
          >
            <span class="qsl-w-6 qsl-shrink-0 qsl-text-center qsl-text-sm qsl-text-gray-500">{{
              index + 1
            }}</span>
            <span aria-hidden="true" class="qsl-text-gray-400">☰</span>
            <span class="qsl-min-w-0 qsl-flex-1 qsl-text-sm qsl-text-gray-800"
              >{{ item.name
              }}<span v-if="!item.enabled" class="qsl-ml-2 qsl-text-xs qsl-text-gray-500"
                >已下架</span
              ><small class="qsl-block qsl-break-all qsl-text-xs qsl-text-gray-500">{{
                item.cardDesignId
              }}</small></span
            >
            <div class="qsl-flex qsl-shrink-0 qsl-gap-1">
              <VButton
                size="sm"
                :aria-label="`将 ${item.name} 上移`"
                :disabled="!canReorder || busy || order.data.value.auditPending || index === 0"
                @click="moveBy(item.cardDesignId, -1)"
                >上移</VButton
              >
              <VButton
                size="sm"
                :aria-label="`将 ${item.name} 下移`"
                :disabled="
                  !canReorder || busy || order.data.value.auditPending || index === items.length - 1
                "
                @click="moveBy(item.cardDesignId, 1)"
                >下移</VButton
              >
            </div>
          </li>
        </ol>
      </template>
    </div>
    <template #footer>
      <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
        <VButton
          type="secondary"
          :loading="saving"
          :disabled="!canReorder || busy || !dirty || Boolean(order.data.value?.auditPending)"
          @click="save"
          >保存顺序</VButton
        >
        <VButton :disabled="busy || order.loading.value" @click="reload">重新加载</VButton>
        <VButton :disabled="busy" @click="close">关闭</VButton>
      </div>
    </template>
  </VModal>
</template>
