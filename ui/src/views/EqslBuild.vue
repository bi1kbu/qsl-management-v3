<script setup lang="ts">
import { VAlert, VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, onMounted, ref, shallowRef, watch } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import { writeFailure, type CallsignInstance, type Qso, type RequestFailure } from '../api'
import {
  eqslDeliveryApi,
  eqslTaskLabels,
  type EqslBuildCandidate,
  type EqslBuildInput,
  type EqslBuildPage,
} from '../eqsl-delivery-api'
import { defaultQsoOrder, type QsoOrder } from '../qso-query'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'
import { createSubmission } from '../submission'
import { commandMustKeepOriginal } from '../received-card-api'
import { displayQsoTime, displayTimeText } from '../time-display'
import { useTimeDisplay } from '../use-time-display'
import EqslSendTemplatePicker from '../components/EqslSendTemplatePicker.vue'
import EqslTaskList from '../components/EqslTaskList.vue'
import HeaderSearchField from '../components/HeaderSearchField.vue'
import ListCardHeader from '../components/ListCardHeader.vue'
import ListFilterToggle from '../components/ListFilterToggle.vue'
import ListPagination from '../components/ListPagination.vue'
import QsoTable from '../components/QsoTable.vue'
import RequestState from '../components/RequestState.vue'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const router = useRouter()
const { timeZone } = useTimeDisplay()
const canRead = computed(
  () =>
    props.instance.permissions.p03Operate ||
    props.instance.permissions.p03Manage ||
    props.instance.permissions.canContinueCards ||
    props.instance.permissions.canManageExistingCards,
)
const canCreate = computed(
  () =>
    (props.instance.permissions.p03Operate || props.instance.permissions.p03Manage) &&
    !props.instance.blocked,
)
const qsos = useScopedRequest<EqslBuildPage>()
const builtCards = computed(() => qsos.data.value?.builtCards ?? {})
const pendingBuilds = computed(() => qsos.data.value?.pendingBuilds ?? {})
const requested = useScopedRequest<EqslBuildCandidate>()
const requestedCardId = computed(() => requested.data.value?.cardId)
const requestedTask = computed(() => requested.data.value?.pendingBuild)
const qsoPage = ref(1)
const keyword = ref('')
const applied = ref('')
const showBuilt = ref(false)
const builtHighlight = 'qsl-eqsl-built-highlight'
const order = ref<QsoOrder>(defaultQsoOrder)
const selectableQsos = computed(() =>
  (qsos.data.value?.items ?? []).filter((qso) => canSelectQso(qso.qsoId)),
)
const selected = ref<Qso[]>([])
const imageTemplate = ref<{ id: string; name: string }>()
const showTemplatePicker = ref(false)
const busy = ref(false)
const finished = ref(false)
const error = ref('')
const pending = shallowRef<EqslBuildInput>()
const uncertain = ref(false)
const submission = createSubmission()
const locked = computed(() => !canCreate.value || busy.value || Boolean(pending.value))
const dirty = computed(
  () => !finished.value && Boolean(selected.value.length || imageTemplate.value || pending.value),
)
const canPrepare = computed(
  () =>
    canCreate.value &&
    !busy.value &&
    (Boolean(pending.value) || (Boolean(imageTemplate.value) && selected.value.length > 0)),
)
useUnsavedForm(dirty, busy)
const loadQsos = () =>
  canCreate.value
    ? qsos.run(() =>
        eqslDeliveryApi.buildCandidates(props.instance.callsignId, {
          page: qsoPage.value,
          size: 20,
          keyword: applied.value.trim() || undefined,
          includeBuilt: showBuilt.value,
          ...order.value,
        }),
      )
    : qsos.clear()
watch(qsoPage, loadQsos)
watch(showBuilt, firstPage)
watch([qsos.failure, requested.failure], (failures) => {
  for (const failure of failures) if (failure?.forbidden) emit('access-denied', failure)
})
onMounted(async () => {
  if (!canRead.value) return
  await loadQsos()
  await loadRequested()
})
function canSelectQso(id: string) {
  return !builtCards.value[id] && !pendingBuilds.value[id]
}
async function loadRequested() {
  const qsoId = route.query.qsoId
  if (!canCreate.value || typeof qsoId !== 'string') return
  const value = await requested.run(() =>
    eqslDeliveryApi.buildCandidate(props.instance.callsignId, qsoId),
  )
  if (
    value &&
    !value.cardId &&
    !value.pendingBuild &&
    !selected.value.some((qso) => qso.qsoId === qsoId)
  ) {
    selected.value.push(value.qso)
  }
}
function retryCandidates() {
  if (qsos.failure.value) void loadQsos()
  if (requested.failure.value) void loadRequested()
}
function buildTaskRoute(taskId: string) {
  return {
    name: 'QslEqslBuildTask',
    params: { taskId },
    query: { callsignId: props.instance.callsignId },
  }
}
function search() {
  applied.value = keyword.value
  firstPage()
}
function firstPage() {
  if (qsoPage.value !== 1) qsoPage.value = 1
  else void loadQsos()
}
function sortRows(next: QsoOrder) {
  order.value = next
  firstPage()
}
function selectPage(checked: boolean) {
  if (locked.value) return
  const ids = new Set(selectableQsos.value.map((qso) => qso.qsoId))
  if (!checked) {
    selected.value = selected.value.filter((qso) => !ids.has(qso.qsoId))
    return
  }
  const already = new Set(selected.value.map((qso) => qso.qsoId))
  const additions = selectableQsos.value.filter((qso) => !already.has(qso.qsoId))
  if (selected.value.length + additions.length > 100) {
    error.value = '每批最多选择 100 条通联。请减少已选数量后再全选本页。'
    return
  }
  selected.value = [...selected.value, ...additions]
}
function selectQso(id: string, checked: boolean) {
  if (locked.value) return
  if (!checked) {
    selected.value = selected.value.filter((item) => item.qsoId !== id)
    return
  }
  if (selected.value.some((item) => item.qsoId === id)) return
  if (!canSelectQso(id)) return
  if (selected.value.length >= 100) {
    error.value = '每批最多选择 100 条通联。'
    return
  }
  const qso = qsos.data.value?.items.find((item) => item.qsoId === id)
  if (qso) selected.value.push(qso)
}
function chooseTemplate(value: { id: string; name: string }) {
  if (locked.value) return
  imageTemplate.value = value
  showTemplatePicker.value = false
}
async function prepare() {
  if (!canPrepare.value) return
  busy.value = true
  error.value = ''
  try {
    if (!pending.value) {
      const body = {
        imageTemplateId: imageTemplate.value!.id,
        qsoIds: selected.value.map((item) => item.qsoId),
      }
      pending.value = { ...body, requestId: submission.forBody(body) }
    }
    const result = await eqslDeliveryApi.prepareBuild(props.instance.callsignId, pending.value)
    finished.value = true
    pending.value = undefined
    uncertain.value = false
    busy.value = false
    await router.push(buildTaskRoute(result.taskId))
  } catch (cause) {
    const failure = writeFailure(cause)
    uncertain.value = commandMustKeepOriginal(uncertain.value, failure.status)
    if (!uncertain.value) {
      pending.value = undefined
      submission.reset()
    }
    error.value = failure.message
    if (failure.forbidden && !uncertain.value) emit('access-denied', failure)
  } finally {
    busy.value = false
  }
}
</script>
<template>
  <div class="qsl-space-y-4">
    <VAlert v-if="!canRead" :closable="false" type="info" title="当前无电子卡使用权限" />
    <template v-else>
      <EqslTaskList
        :callsign-id="instance.callsignId"
        kind="BUILD"
        @access-denied="(failure) => emit('access-denied', failure)"
      />
      <VAlert
        v-if="error"
        :closable="false"
        type="error"
        title="未能完成操作"
        :description="error"
      />
      <VAlert
        v-if="pending"
        :closable="false"
        type="warning"
        title="任务创建结果尚未确认"
        description="已保留本次选择。请点击「核对并重试原任务」，以免重复建立任务。"
      />
      <VAlert
        v-if="instance.blocked"
        :closable="false"
        type="warning"
        title="当前实例已封锁，不能新制卡"
        description="可在已有电子卡或任务的详情页查看可继续办理的操作。"
      />
      <VAlert v-if="requestedCardId" :closable="false" type="info" title="此通联已制卡">
        <template #actions>
          <VButton
            :route="{
              name: 'QslEqslCardDetail',
              params: { cardId: requestedCardId },
              query: { callsignId: instance.callsignId },
            }"
            >查看电子卡</VButton
          >
        </template>
      </VAlert>
      <VAlert
        v-else-if="requestedTask"
        :closable="false"
        type="info"
        :title="`此通联已有制卡任务 · ${eqslTaskLabels[requestedTask.state]}`"
      >
        <template #actions>
          <VButton :route="buildTaskRoute(requestedTask.taskId)">查看制卡任务</VButton>
        </template>
      </VAlert>
      <VCard v-if="canCreate" :body-class="['!qsl-p-0']">
        <template #header>
          <ListCardHeader title="选择制卡通联">
            <form class="qsl-list-toolbar" @submit.prevent="search">
              <ListFilterToggle v-model:active="showBuilt">显示已制卡</ListFilterToggle>
              <HeaderSearchField
                v-model="keyword"
                label="搜索通联"
                placeholder="搜索对方呼号、模式或地点"
              /><VButton @click="search">查询通联</VButton>
            </form>
          </ListCardHeader>
        </template>
        <RequestState
          :loading="qsos.loading.value || requested.loading.value"
          :failure="qsos.failure.value || requested.failure.value"
          @retry="retryCandidates"
        />
        <template v-if="qsos.data.value">
          <VEmpty
            v-if="!qsos.data.value.items.length"
            title="没有符合条件的通联"
            message="请调整查询条件。"
          />
          <QsoTable
            v-else
            :items="qsos.data.value.items"
            :page="qsoPage"
            :row-class="(qso) => (builtCards[qso.qsoId] ? builtHighlight : undefined)"
            :selected-ids="locked && !showBuilt ? undefined : selected.map((item) => item.qsoId)"
            :selectable-ids="locked ? [] : selectableQsos.map((item) => item.qsoId)"
            :order="order"
            :busy="qsos.loading.value"
            @select-page="selectPage"
            @sort="sortRows"
          >
            <template #selection="{ qso }">
              <RouterLink
                v-if="builtCards[qso.qsoId]"
                class="qsl-whitespace-nowrap qsl-underline qsl-underline-offset-2"
                :to="{
                  name: 'QslEqslCardDetail',
                  params: { cardId: builtCards[qso.qsoId] },
                  query: { callsignId: instance.callsignId },
                }"
                >已制卡</RouterLink
              >
              <RouterLink
                v-else-if="pendingBuilds[qso.qsoId]"
                class="qsl-whitespace-nowrap qsl-underline qsl-underline-offset-2"
                title="查看制卡任务"
                :to="buildTaskRoute(pendingBuilds[qso.qsoId].taskId)"
                >{{ eqslTaskLabels[pendingBuilds[qso.qsoId].state] }}</RouterLink
              >
              <FormKit
                v-else-if="!locked"
                type="checkbox"
                :model-value="selected.some((item) => item.qsoId === qso.qsoId)"
                :aria-label="`选择 ${qso.call || qso.qsoId}`"
                @update:model-value="selectQso(qso.qsoId, Boolean($event))"
              />
            </template>
          </QsoTable>
        </template>
        <template v-if="qsos.data.value" #footer
          ><ListPagination
            :page="qsoPage"
            :size="qsos.data.value.size"
            :total="qsos.data.value.total"
            @change="(value) => (qsoPage = value)"
        /></template>
      </VCard>
      <VCard v-if="canCreate || pending" title="卡图模板与所选通联">
        <div class="qsl-space-y-4">
          <div class="qsl-flex qsl-flex-wrap qsl-gap-3">
            <VButton :disabled="locked" @click="showTemplatePicker = !showTemplatePicker"
              >卡图模板：{{ imageTemplate?.name || '请选择' }}</VButton
            >
          </div>
          <EqslSendTemplatePicker
            v-if="showTemplatePicker"
            :callsign-id="instance.callsignId"
            kind="image"
            :disabled="locked"
            @select="chooseTemplate"
            @access-denied="(failure) => emit('access-denied', failure)"
          />
          <p class="qsl-text-sm qsl-text-gray-600">
            已选 {{ selected.length }} / 100 条。每条通联生成一张电子卡。
          </p>
          <ol class="qsl-divide-y qsl-divide-gray-100">
            <li v-for="(item, index) in selected" :key="item.qsoId" class="qsl-space-y-2 qsl-py-3">
              <div class="qsl-flex qsl-flex-wrap qsl-items-center qsl-justify-between qsl-gap-2">
                <strong class="qsl-text-sm"
                  >{{ index + 1 }}. {{ item.stationCallsign || '我方呼号未知' }} →
                  {{ item.call || '对方呼号未知' }} ·
                  {{ displayTimeText(displayQsoTime(item.qsoDate, item.timeOn, timeZone)) }}</strong
                >
                <VButton size="sm" :disabled="locked" @click="selectQso(item.qsoId, false)"
                  >移除选择</VButton
                >
              </div>
            </li>
          </ol>
          <VButton type="secondary" :disabled="!canPrepare" :loading="busy" @click="prepare">{{
            pending ? '核对并重试原任务' : '生成待确认制卡任务'
          }}</VButton>
          <p class="qsl-text-xs qsl-text-gray-500">确认后生成卡图并保存为 Halo 公开附件。</p>
        </div>
      </VCard>
    </template>
  </div>
</template>

<style scoped>
:deep(tr.qsl-eqsl-built-highlight) {
  @apply !qsl-bg-blue-100;
}
</style>
