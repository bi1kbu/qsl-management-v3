<script setup lang="ts">
import { Dialog, Toast, VAlert, VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, onScopeDispose, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { stores } from '@halo-dev/ui-shared'
import { readPreissuedBatch, savePreissuedBatch } from '../preissued-batch-recovery'
import { writeFailure, type CallsignInstance, type RequestFailure } from '../api'
import {
  cardApi,
  type CardDesign,
  type DesignInventory,
  type Page,
  type ProductionMethod,
} from '../card-api'
import { eyeballApi, type EyeballActivity } from '../eyeball-api'
import {
  preissuedCardApi,
  preissuedCardNumbers,
  scannedPreissuedCardId,
  type PreissueInput,
  type PreissueInspection,
  type PreissueResult,
  type PreissuedCard,
  type IssuePreissuedInput,
  type PreissueActivityMatch,
} from '../preissued-card-api'
import ClockTimePicker from '../components/ClockTimePicker.vue'
import ListCardHeader from '../components/ListCardHeader.vue'
import ListPagination from '../components/ListPagination.vue'
import PreissuedCardScanner from '../components/PreissuedCardScanner.vue'
import RequestState from '../components/RequestState.vue'
import RecordExportButton from '../components/RecordExportButton.vue'
import { saveFile } from '../save-download'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const userStore = stores.currentUser()
const username = computed(() => userStore.currentUser?.user.metadata.name)
const list = useScopedRequest<Page<PreissuedCard>>()
const designs = useScopedRequest<Page<CardDesign>>()
const inventory = useScopedRequest<DesignInventory>()
const activities = useScopedRequest<EyeballActivity[]>()
const match = useScopedRequest<PreissueActivityMatch>()
const selected = useScopedRequest<PreissuedCard>()
const page = ref(1)
const designPage = ref(1)
const designId = ref('')
const quantity = ref('1')
const creating = ref(false)
const issuing = ref(false)
const batchFailure = ref('')
const issueFailure = ref('')
const batchResult = ref<PreissueResult>()
const batchInspection = ref<PreissueInspection>()
const inspecting = ref(false)
const recoveryFailure = ref(false)
const pendingBatch = ref<PreissueInput>()
const pendingIssue = ref<{ cardId: string; input: IssuePreissuedInput }>()
const cardNumber = ref('')
const call = ref('')
const activityId = ref('')
const automaticTime = ref(true)
const date = ref('')
const time = ref('')
const location = ref('')
const myCity = ref('')
const myCityIntl = ref('')
const message = ref('')
const method = ref<ProductionMethod | ''>('')
const confirmed = ref(false)
const busy = computed(() => creating.value || issuing.value || inspecting.value)
const canCreate = computed(
  () =>
    !!username.value &&
    !recoveryFailure.value &&
    props.instance.permissions.p03Operate &&
    !props.instance.blocked,
)
const canIssue = computed(() => props.instance.permissions.canContinueCards)
const design = computed(() =>
  designs.data.value?.items.find((value) => value.cardDesignId === designId.value),
)
const availableActivities = computed(() =>
  (activities.data.value ?? []).filter((value) => !value.auditPending),
)
const chosenActivity = computed(() =>
  availableActivities.value.find(
    (value) => value.id === (activityId.value || match.data.value?.activity?.id),
  ),
)
const blank = computed(() => {
  const card = selected.data.value
  return (
    !!card?.preissue && !card.preissue.issue && !card.deleted && !card.released && !card.voiding
  )
})
const formLocked = computed(() => busy.value || !!pendingIssue.value || !canIssue.value)
const dirty = computed(
  () => !!pendingBatch.value || !!pendingIssue.value || (!!blank.value && !!call.value.trim()),
)
useUnsavedForm(dirty, busy)
let revision = 0
onScopeDispose(() => revision++)

const loadList = () => list.run(() => preissuedCardApi.list(props.instance.callsignId, page.value))
const loadDesigns = () =>
  designs.run(() =>
    cardApi.designs(props.instance.callsignId, designPage.value, {
      selectable: true,
      usage: 'EYEBALL_OFFLINE',
    }),
  )
const loadActivities = () => activities.run(() => eyeballApi.activities(props.instance.callsignId))
const loadMatch = () => {
  if (!blank.value || (!automaticTime.value && !date.value)) return match.clear()
  return match.run(() =>
    preissuedCardApi.activityMatch(
      props.instance.callsignId,
      automaticTime.value ? null : date.value,
    ),
  )
}
watch(page, loadList)
watch(designPage, () => {
  designId.value = ''
  void loadDesigns()
})
watch(designId, () => {
  inventory.clear()
  if (designId.value)
    void inventory.run(() => cardApi.designInventory(props.instance.callsignId, designId.value))
})
watch([automaticTime, date, blank], loadMatch)
watch(automaticTime, (automatic) => {
  if (!automatic) {
    const now = new Date().toISOString()
    date.value = match.data.value?.date || now.slice(0, 10)
    time.value = now.slice(11, 19)
  }
})
watch(
  [
    list.failure,
    designs.failure,
    inventory.failure,
    activities.failure,
    selected.failure,
    match.failure,
  ],
  (failures) => {
    for (const failure of failures) if (failure?.forbidden) emit('access-denied', failure)
  },
)
watch(
  [() => props.instance.callsignId, username],
  () => {
    revision++
    list.clear()
    designs.clear()
    inventory.clear()
    activities.clear()
    selected.clear()
    match.clear()
    pendingBatch.value = undefined
    pendingIssue.value = undefined
    batchResult.value = undefined
    batchInspection.value = undefined
    recoveryFailure.value = false
    inspecting.value = false
    batchFailure.value = ''
    issueFailure.value = ''
    creating.value = false
    issuing.value = false
    page.value = 1
    designPage.value = 1
    designId.value = ''
    quantity.value = '1'
    cardNumber.value = ''
    resetIssueFields()
    if (username.value) {
      try {
        pendingBatch.value = readPreissuedBatch(username.value, props.instance.callsignId)
        if (pendingBatch.value) {
          designId.value = pendingBatch.value.cardDesignId
          quantity.value = String(pendingBatch.value.quantity)
        }
      } catch (error) {
        recoveryFailure.value = true
        batchFailure.value =
          error instanceof Error ? error.message : '无法读取保留的预制批次，请核对后再操作。'
      }
    }
    void loadList()
    void loadDesigns()
    void loadActivities()
    if (typeof route.query.cardId === 'string') {
      cardNumber.value = route.query.cardId
      void lookup()
    }
  },
  { immediate: true },
)

if (!username.value)
  void userStore.fetchCurrentUser().catch((error: unknown) => failure(error, 'batch'))
watch(
  cardNumber,
  (value) => {
    if (!pendingIssue.value && selected.data.value && value.trim() !== selected.data.value.cardId) {
      selected.clear()
      resetIssueFields()
    }
  },
  { flush: 'sync' },
)

function scanFailure(value: string) {
  selected.clear()
  resetIssueFields()
  issueFailure.value = value
}

function resetIssueFields() {
  call.value = ''
  activityId.value = ''
  automaticTime.value = true
  date.value = ''
  time.value = ''
  location.value = ''
  myCity.value = ''
  myCityIntl.value = ''
  message.value = ''
  method.value = ''
  confirmed.value = false
}

function failure(error: unknown, target: 'batch' | 'issue') {
  const result = writeFailure(error)
  if (target === 'batch') batchFailure.value = result.message
  else issueFailure.value = result.message
  if (result.forbidden) emit('access-denied', result)
  return result
}

async function createBatch() {
  if (!canCreate.value || busy.value || !username.value) return
  const firstAttempt = !pendingBatch.value
  if (!pendingBatch.value) {
    const count = Number(quantity.value)
    if (!design.value || !Number.isInteger(count) || count < 1 || count > 100) {
      batchFailure.value = '请选择卡款并填写 1 至 100 的整数数量。'
      return
    }
    pendingBatch.value = {
      requestId: crypto.randomUUID(),
      cardDesignId: design.value.cardDesignId,
      designVersion: design.value.version,
      quantity: count,
    }
    batchResult.value = undefined
  }
  const actor = username.value
  const callsignId = props.instance.callsignId
  try {
    savePreissuedBatch(actor, callsignId, pendingBatch.value)
  } catch {
    batchFailure.value = '无法保存续办请求，请允许本站会话存储后重试。此次尚未提交。'
    return
  }
  batchInspection.value = undefined
  const current = revision
  creating.value = true
  batchFailure.value = ''
  try {
    const result = await preissuedCardApi.create(props.instance.callsignId, {
      ...pendingBatch.value,
    })
    if (current !== revision) return
    batchResult.value = result
    if (result.complete) {
      savePreissuedBatch(actor, callsignId)
      pendingBatch.value = undefined
      Toast.success(`已预制 ${result.items.length} 张卡片。`)
    } else {
      batchFailure.value = result.failure?.message || '本批尚未完成，请续办并核对结果。'
      if (result.failure?.status === 401 || result.failure?.status === 403) {
        emit('access-denied', {
          forbidden: true,
          status: result.failure.status,
          message: batchFailure.value,
        })
      }
    }
    await loadList()
    if (designId.value)
      await inventory.run(() => cardApi.designInventory(props.instance.callsignId, designId.value))
  } catch (error) {
    if (current !== revision) return
    const result = failure(error, 'batch')
    // A rejected whole request has no saved items; uncertain results keep the exact request.
    if (firstAttempt && result.status !== undefined && result.status < 500 && !batchResult.value) {
      try {
        savePreissuedBatch(actor, callsignId)
        pendingBatch.value = undefined
      } catch {
        batchFailure.value += ' 无法清除保留的请求，请核对原批次。'
      }
    }
  } finally {
    if (current === revision) creating.value = false
  }
}

async function inspectBatch() {
  if (!pendingBatch.value || busy.value) return
  const current = revision
  inspecting.value = true
  batchInspection.value = undefined
  batchFailure.value = ''
  try {
    const result = await preissuedCardApi.inspectBatch(
      props.instance.callsignId,
      pendingBatch.value,
    )
    if (current === revision) batchInspection.value = result
  } catch (error) {
    if (current === revision) failure(error, 'batch')
  } finally {
    if (current === revision) inspecting.value = false
  }
}

function finishBatch() {
  if (!batchInspection.value || !pendingBatch.value || busy.value || !username.value) return
  const existing = batchInspection.value.items.filter((item) => item.exists).length
  const remaining = batchInspection.value.quantity - existing
  const current = revision
  Dialog.warning({
    title: '结束本批剩余预制？',
    description: `已分配 ${existing} 个卡号，保留已有卡片与库存占用；剩余 ${remaining} 张不再继续预制。如需补制，请仅填写未生成数量。`,
    confirmText: '结束本批',
    cancelText: '保留并续办',
    showCancel: true,
    onConfirm: () => {
      if (current !== revision || !username.value) return
      try {
        savePreissuedBatch(username.value, props.instance.callsignId)
        pendingBatch.value = undefined
        quantity.value = remaining > 0 ? String(remaining) : '1'
        batchFailure.value = ''
        Toast.success('已结束本批续办，已有卡片保持不变。')
      } catch (error) {
        failure(error, 'batch')
      }
    },
  })
}

function download(cards: { cardId: string }[]) {
  saveFile(
    new Blob([preissuedCardNumbers(cards)], { type: 'text/plain;charset=utf-8' }),
    `preissued-${props.instance.callsign}-${new Date().toISOString().slice(0, 10)}.txt`,
  )
}

async function lookup(raw?: string) {
  if (busy.value || pendingIssue.value) return
  issueFailure.value = ''
  let id: string
  try {
    id = scannedPreissuedCardId(raw ?? cardNumber.value)
  } catch (error) {
    failure(error, 'issue')
    return
  }
  cardNumber.value = id
  resetIssueFields()
  await selected.run(() => preissuedCardApi.get(props.instance.callsignId, id))
  void loadMatch()
}

function applyActivityDefaults() {
  const defaults = chosenActivity.value?.defaults
  if (!defaults || formLocked.value) return
  if (!myCity.value) myCity.value = defaults.myCity || ''
  if (!myCityIntl.value) myCityIntl.value = defaults.myCityIntl || ''
  if (!message.value) message.value = defaults.message || ''
}

async function issue() {
  if (!canIssue.value || busy.value || !blank.value || match.loading.value) return
  const currentScope = revision
  if (!pendingIssue.value && automaticTime.value && !activityId.value) {
    await loadMatch()
    if (currentScope !== revision) return
  }
  const card = selected.data.value
  if (!card) return
  if (cardNumber.value.trim() !== card.cardId) {
    issueFailure.value = '卡号已改变，请重新读取卡片。'
    return
  }
  if (!pendingIssue.value) {
    if (
      !call.value.trim() ||
      !method.value ||
      !confirmed.value ||
      (!automaticTime.value && (!date.value || !time.value))
    ) {
      issueFailure.value = '请填写对方呼号、制卡方式及所需日期时间，并确认实物已完成且实际发出。'
      return
    }
    if (!activityId.value && (!match.data.value || !match.data.value.activity)) {
      issueFailure.value = match.data.value?.candidates.length
        ? '该日期有多个匹配活动，请手动选择本次活动。'
        : '请先读取日期匹配结果，或手动选择活动。'
      return
    }
    pendingIssue.value = {
      cardId: card.cardId,
      input: {
        requestId: crypto.randomUUID(),
        version: card.version,
        call: call.value.trim().toUpperCase(),
        activityId: activityId.value || null,
        date: automaticTime.value ? null : date.value,
        time: automaticTime.value ? null : time.value,
        location: location.value || null,
        myCity: myCity.value || null,
        myCityIntl: myCityIntl.value || null,
        message: message.value || null,
        method: method.value,
      },
    }
  }
  const current = revision
  const command = pendingIssue.value
  issuing.value = true
  issueFailure.value = ''
  try {
    const result = await preissuedCardApi.issue(
      props.instance.callsignId,
      command.cardId,
      command.input,
    )
    if (current !== revision) return
    selected.data.value = result
    pendingIssue.value = undefined
    Toast.success('已绑定对方资料并记录实际面交。')
    await loadList()
  } catch (error) {
    if (current !== revision) return
    const result = failure(error, 'issue')
    if (result.status !== undefined && result.status < 500) {
      pendingIssue.value = undefined
      if (result.status === 409) {
        await selected.run(() => preissuedCardApi.get(props.instance.callsignId, command.cardId))
        void loadMatch()
      }
    }
  } finally {
    if (current === revision) issuing.value = false
  }
}
</script>

<template>
  <div class="qsl-space-y-4">
    <VCard title="批量预制空白卡">
      <p class="qsl-mb-3 qsl-text-sm qsl-text-gray-600">
        选择卡款和数量后分配卡号并占用库存；对方呼号、活动和交换资料在实际发卡时填写。
      </p>
      <VAlert
        v-if="!canCreate"
        type="info"
        :closable="false"
        description="当前实例或权限不允许新建预制卡。"
      />
      <RequestState
        :loading="designs.loading.value"
        :failure="designs.failure.value"
        @retry="loadDesigns"
      />
      <form v-if="designs.data.value" class="qsl-space-y-3" @submit.prevent="createBatch">
        <div class="qsl-grid qsl-gap-3 sm:qsl-grid-cols-2">
          <FormKit
            v-model="designId"
            type="select"
            label="卡款 *"
            :options="[
              { label: '请选择卡款', value: '' },
              ...designs.data.value.items.map((item) => ({
                label: item.name,
                value: item.cardDesignId,
              })),
            ]"
            :disabled="!canCreate || busy || !!pendingBatch"
            :delay="0"
          />
          <FormKit
            v-model="quantity"
            type="number"
            label="预制数量 *"
            min="1"
            max="100"
            step="1"
            :disabled="!canCreate || busy || !!pendingBatch"
            :delay="0"
          />
        </div>
        <ListPagination
          v-if="designs.data.value.total > designs.data.value.size"
          :page="designs.data.value.page"
          :size="designs.data.value.size"
          :total="designs.data.value.total"
          :disabled="busy || !!pendingBatch"
          @change="designPage = $event"
        />
        <RequestState :loading="inventory.loading.value" :failure="inventory.failure.value" />
        <p v-if="inventory.data.value" class="qsl-text-sm qsl-text-gray-600">
          当前可建卡 {{ inventory.data.value.creatable }} 张。
        </p>
        <VAlert v-if="batchFailure" type="error" :closable="false" :description="batchFailure" />
        <p v-if="pendingBatch" class="qsl-text-sm qsl-text-amber-700">
          本批
          {{ pendingBatch.quantity }}
          张卡的续办请求已保留在本标签页。继续办理不会重复占用库存；请勿关闭标签页后重新预制整批。
        </p>
        <VButton
          type="secondary"
          :disabled="!canCreate || busy || (!pendingBatch && !design)"
          :loading="creating"
          @click="createBatch"
          >{{ pendingBatch ? '续办本次预制' : '分配卡号并占用库存' }}</VButton
        >
      </form>
      <div v-if="pendingBatch" class="qsl-mt-3 qsl-space-y-2">
        <VButton :disabled="busy" :loading="inspecting" @click="inspectBatch"
          >只读核对本批卡号</VButton
        >
      </div>
      <div v-if="batchInspection" class="qsl-mt-3 qsl-space-y-2">
        <p class="qsl-text-sm">
          已分配 {{ batchInspection.items.filter((item) => item.exists).length }} /
          {{ batchInspection.quantity }}
          个卡号。已发卡、已释放和已删除的卡也计入已分配，不重新占量。
        </p>
        <FormKit
          type="textarea"
          label="核对到的已分配卡号"
          :model-value="preissuedCardNumbers(batchInspection.items.filter((item) => item.exists))"
          readonly
          rows="4"
        />
        <div class="qsl-flex qsl-gap-2">
          <VButton
            :disabled="!batchInspection.items.some((item) => item.exists)"
            @click="download(batchInspection.items.filter((item) => item.exists))"
            >导出已分配卡号</VButton
          >
          <VButton v-if="pendingBatch" :disabled="busy" @click="finishBatch"
            >结束本批剩余预制</VButton
          >
        </div>
      </div>
      <div v-if="batchResult?.items.length" class="qsl-mt-4 qsl-space-y-2">
        <p class="qsl-text-sm">
          本批已确认 {{ batchResult.items.length }} / {{ batchResult.quantity }} 张。
        </p>
        <FormKit
          type="textarea"
          label="本批已确认的卡号"
          :model-value="preissuedCardNumbers(batchResult.items)"
          readonly
          rows="5"
        />
        <VButton @click="download(batchResult.items)">导出本批已确认卡号</VButton>
        <p class="qsl-text-xs qsl-text-gray-500">
          每行一个完整卡号。印制二维码时使用卡号原文；扫码后仍须具有本实例卡片操作权限。
        </p>
      </div>
    </VCard>

    <VCard title="扫码或填写卡号发卡">
      <form class="qsl-space-y-3" @submit.prevent="lookup()">
        <FormKit
          v-model="cardNumber"
          type="text"
          label="完整卡号 *"
          placeholder="eye-blank-…"
          help="可用扫码枪输入后按回车，也可粘贴或填写完整卡号。"
          :disabled="busy || !!pendingIssue"
          :delay="0"
        />
        <div class="qsl-flex qsl-gap-2">
          <VButton
            :disabled="busy || !!pendingIssue || !cardNumber.trim()"
            :loading="selected.loading.value"
            @click="lookup()"
            >读取卡片</VButton
          >
        </div>
        <PreissuedCardScanner
          v-if="!pendingIssue && !busy"
          @scan="lookup"
          @failure="scanFailure"
          :key="instance.callsignId"
        />
      </form>
      <RequestState
        :loading="selected.loading.value"
        :failure="selected.failure.value"
        @retry="lookup()"
      />
      <VAlert
        v-if="issueFailure"
        class="qsl-mt-3"
        type="error"
        :closable="false"
        :description="issueFailure"
      />
      <div v-if="selected.data.value" class="qsl-mt-4 qsl-space-y-3">
        <p class="qsl-break-all qsl-text-sm">
          <strong>{{ selected.data.value.designName }}</strong> · {{ selected.data.value.cardId }}
        </p>
        <div v-if="selected.data.value.preissue?.issue" class="qsl-space-y-2">
          <VAlert
            type="success"
            :closable="false"
            description="此卡已完成绑定并记录面交，不能再次发卡。"
          />
          <p class="qsl-text-sm">
            对方：{{ selected.data.value.eyeball?.fields.call }} · 活动：{{
              selected.data.value.eyeball?.activity?.name
            }}
            · UTC {{ selected.data.value.handover?.date }} {{ selected.data.value.handover?.time }}
          </p>
        </div>
        <VAlert
          v-else-if="!blank"
          type="info"
          :closable="false"
          description="此卡已释放、删除或作废，不能用于发卡。"
        />
        <form v-else class="qsl-space-y-3" @submit.prevent="issue">
          <VAlert
            v-if="!canIssue"
            type="info"
            :closable="false"
            description="当前账号没有本实例的卡片操作权限。"
          />
          <FormKit
            v-model="call"
            type="text"
            label="对方呼号 *"
            maxlength="64"
            :disabled="formLocked"
            :delay="0"
          />
          <FormKit
            v-model="automaticTime"
            type="checkbox"
            label="日期时间使用提交时刻（UTC）"
            :disabled="formLocked"
            :delay="0"
          />
          <div v-if="!automaticTime" class="qsl-grid qsl-gap-3 sm:qsl-grid-cols-2">
            <FormKit
              v-model="date"
              type="date"
              label="实际交换及面交日期（UTC） *"
              :disabled="formLocked"
              :delay="0"
            />
            <ClockTimePicker
              v-model="time"
              label="实际交换及面交时间（UTC） *"
              :disabled="formLocked"
            />
          </div>
          <RequestState
            :loading="activities.loading.value || match.loading.value"
            :failure="activities.failure.value || match.failure.value"
            @retry="(loadActivities(), loadMatch())"
          />
          <FormKit
            v-model="activityId"
            type="select"
            label="换卡活动 *"
            :options="[
              { label: '按实际日期自动选择', value: '' },
              ...availableActivities.map((item) => ({ label: item.name, value: item.id })),
            ]"
            :disabled="formLocked"
            :delay="0"
          />
          <p v-if="!activityId && match.data.value?.activity" class="qsl-text-sm qsl-text-gray-600">
            {{ match.data.value.date }} 自动带入：{{ match.data.value.activity.name }}。提交时按实际
            UTC 日期重新核对。
          </p>
          <VAlert
            v-else-if="!activityId && match.data.value?.candidates.length"
            type="warning"
            :closable="false"
            :description="`该日期匹配多个活动（${match.data.value.candidates.map((item) => item.name).join('、')}），请手动选择。`"
          />
          <p v-if="activityId" class="qsl-text-xs qsl-text-gray-500">
            已手动选择活动，提交时保留此选择。
          </p>
          <VButton :disabled="formLocked || !chosenActivity" @click="applyActivityDefaults"
            >将活动预设带入下方空白项</VButton
          >
          <div class="qsl-grid qsl-gap-3 sm:qsl-grid-cols-2">
            <FormKit
              v-model="myCity"
              type="text"
              label="我方 QTH（中文）"
              maxlength="500"
              :disabled="formLocked"
              :delay="0"
            />
            <FormKit
              v-model="myCityIntl"
              type="text"
              label="我方 QTH（英文）"
              maxlength="500"
              :disabled="formLocked"
              :delay="0"
            />
          </div>
          <FormKit
            v-model="location"
            type="text"
            label="交换地点"
            maxlength="500"
            :disabled="formLocked"
            :delay="0"
          />
          <FormKit
            v-model="message"
            type="textarea"
            label="卡面留言"
            maxlength="2000"
            :disabled="formLocked"
            :delay="0"
          />
          <FormKit
            v-model="method"
            type="select"
            label="制卡方式 *"
            :options="[
              { label: '请选择制卡方式', value: '' },
              { label: '手写', value: 'HANDWRITTEN' },
              { label: '外部打印', value: 'EXTERNAL_PRINT' },
            ]"
            :disabled="formLocked"
            :delay="0"
          />
          <FormKit
            v-model="confirmed"
            type="checkbox"
            label="我确认该卡已完成填写或打印，并已实际交给对方。提交后卡面和面交事实冻结。"
            :disabled="formLocked"
            :delay="0"
          />
          <p v-if="pendingIssue" class="qsl-text-sm qsl-text-amber-700">
            提交结果尚待确认。请使用原请求核对；若刷新或离开，请重新扫描同一卡号核对已有面交事实，并在详情补记审计。
          </p>
          <VButton
            type="secondary"
            :disabled="!canIssue || busy || match.loading.value || (!pendingIssue && !confirmed)"
            :loading="issuing"
            @click="issue"
            >{{ pendingIssue ? '核对原发卡请求' : '绑定资料并记录已面交' }}</VButton
          >
        </form>
        <RouterLink
          :to="{
            name: 'QslEyeballCardDetail',
            params: { cardId: selected.data.value.cardId },
            query: { callsignId: instance.callsignId },
          }"
          class="qsl-inline-block qsl-text-sm qsl-text-blue-600"
          >查看卡片详情与审计</RouterLink
        >
      </div>
    </VCard>

    <VCard>
      <template #header
        ><ListCardHeader title="待发预制卡"
          ><RecordExportButton
            :callsign-id="instance.callsignId"
            kind="preissued-cards"
            :query="{}"
            :total="list.data.value?.total"
            :disabled="busy || list.loading.value || !!list.failure.value || !canIssue"
            @access-denied="(value) => emit('access-denied', value)"
          /><VButton :disabled="busy" @click="loadList">刷新</VButton
          ><VButton
            :disabled="!list.data.value?.items.length"
            @click="download(list.data.value?.items || [])"
            >导出本页卡号</VButton
          ></ListCardHeader
        ></template
      >
      <RequestState :loading="list.loading.value" :failure="list.failure.value" @retry="loadList" />
      <VEmpty
        v-if="list.data.value && !list.data.value.items.length"
        title="暂无待发预制卡"
        message="可在上方选择卡款和数量，批量分配卡号。"
      />
      <div v-if="list.data.value?.items.length" class="qsl-table-scroll">
        <table class="qsl-data-table qsl-min-w-[720px]">
          <thead>
            <tr>
              <th>卡号</th>
              <th>卡款</th>
              <th>状态</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="card in list.data.value.items" :key="card.cardId">
              <td class="qsl-break-all">{{ card.cardId }}</td>
              <td>{{ card.designName }}</td>
              <td>{{ card.auditPending ? '审计待补记' : '预制待发' }}</td>
              <td>
                <VButton size="sm" :disabled="busy || !!pendingIssue" @click="lookup(card.cardId)"
                  >填写发卡资料</VButton
                >
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <ListPagination
        v-if="list.data.value"
        :page="list.data.value.page"
        :size="list.data.value.size"
        :total="list.data.value.total"
        :disabled="busy"
        @change="page = $event"
      />
    </VCard>
  </div>
</template>
