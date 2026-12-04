<script setup lang="ts">
import { Dialog, VAlert, VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, ref, shallowRef, watch } from 'vue'
import { RouterLink, useRouter } from 'vue-router'
import { writeFailure, type CallsignInstance, type RequestFailure } from '../api'
import {
  electronicAttemptStatus,
  electronicCardStatus,
  type ElectronicCardRecord,
} from '../card-records-api'
import {
  eqslDeliveryApi,
  type EqslPage,
  type EqslSendCandidate,
  type EqslSendInput,
} from '../eqsl-delivery-api'
import { eqslQrzApi, type QrzWebSession } from '../eqsl-qrz-api'
import { commandMustKeepOriginal } from '../received-card-api'
import { createSubmission } from '../submission'
import { displayQsoTime, displayTimeText } from '../time-display'
import { useScopedRequest } from '../use-scoped-request'
import { useBasicProfileContactBatch } from '../use-basic-profile-contact-batch'
import { useTimeDisplay } from '../use-time-display'
import { useUnsavedForm } from '../use-unsaved-form'
import EqslSendTemplatePicker from '../components/EqslSendTemplatePicker.vue'
import EqslTaskList from '../components/EqslTaskList.vue'
import HeaderSearchField from '../components/HeaderSearchField.vue'
import ListCardHeader from '../components/ListCardHeader.vue'
import ListFilterToggle from '../components/ListFilterToggle.vue'
import ListPagination from '../components/ListPagination.vue'
import PageSelectionHeader from '../components/PageSelectionHeader.vue'
import RequestState from '../components/RequestState.vue'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const router = useRouter()
const { timeZone, label: timeLabel } = useTimeDisplay()
const canRead = computed(() => {
  const permissions = props.instance.permissions
  return (
    permissions.p03Operate ||
    permissions.p03Manage ||
    permissions.canContinueCards ||
    permissions.canManageExistingCards
  )
})
const cards = useScopedRequest<EqslPage<EqslSendCandidate>>()
const page = ref(1)
const keyword = ref('')
const applied = ref('')
const showSent = ref(false)
type SelectableCandidate = EqslSendCandidate & {
  selection: NonNullable<EqslSendCandidate['selection']>
}
type SelectedCard = SelectableCandidate & {
  address: string
  confirmed: boolean
  duplicateRisk: boolean
}
const selected = ref<SelectedCard[]>([])
const selectedById = computed(() => new Map(selected.value.map((item) => [item.card.cardId, item])))
const selectedIds = computed(() => [...selectedById.value.keys()])
const emailSubjects = computed(() => {
  const subjects = new Set<string>()
  for (const { address, selection } of selected.value) {
    if (!address.trim() && selection.recipientSubject) subjects.add(selection.recipientSubject)
  }
  return Array.from(subjects)
})
const filledRecipients = computed(() => selected.value.filter(({ address }) => address.trim()))
const filledRecipientIds = computed(() => filledRecipients.value.map(({ card }) => card.cardId))
const confirmedRecipientIds = computed(() =>
  filledRecipients.value.filter(({ confirmed }) => confirmed).map(({ card }) => card.cardId),
)
const maxBatch = 100
const mailTemplate = ref<{ id: string; name: string }>()
const showTemplate = ref(false)
const error = ref('')
const busy = ref(false)
const finished = ref(false)
const pending = shallowRef<EqslSendInput>()
const uncertain = ref(false)
const submission = createSubmission()
const qrzSession = useScopedRequest<QrzWebSession>()
const emailBatch = useBasicProfileContactBatch()
const operationBusy = computed(
  () => busy.value || qrzSession.loading.value || emailBatch.running.value,
)
const locked = computed(() => !canRead.value || operationBusy.value || Boolean(pending.value))
const canPrepare = computed(
  () =>
    canRead.value &&
    !operationBusy.value &&
    (Boolean(pending.value) ||
      (Boolean(mailTemplate.value) &&
        selected.value.length > 0 &&
        selected.value.every(
          ({ selection, address, confirmed, duplicateRisk }) =>
            confirmed && address.trim() && (!selection.duplicateRiskRequired || duplicateRisk),
        ))),
)
useUnsavedForm(
  computed(
    () => !finished.value && Boolean(selected.value.length || mailTemplate.value || pending.value),
  ),
  operationBusy,
)
const loadCards = () =>
  canRead.value
    ? cards.run(() =>
        eqslDeliveryApi.sendCandidates(props.instance.callsignId, {
          page: page.value,
          size: 20,
          keyword: applied.value,
          includeSent: showSent.value,
        }),
      )
    : cards.clear()
watch([page, canRead], loadCards, { immediate: true })
watch(showSent, firstPage)
watch(cards.failure, (failure) => {
  if (failure?.forbidden) emit('access-denied', failure)
})
const records = computed(() => cards.data.value?.items ?? [])
const selectable = computed(() => records.value.filter(isSelectable))
const pageIds = computed(() => selectable.value.map(({ card }) => card.cardId))
function search() {
  applied.value = keyword.value
  firstPage()
}
function firstPage() {
  if (page.value !== 1) page.value = 1
  else void loadCards()
}
function isSelectable(candidate: EqslSendCandidate): candidate is SelectableCandidate {
  return Boolean(candidate.selection && !candidate.selection.unavailableReason)
}
function displayCall(card: ElectronicCardRecord) {
  return card.identity.calls.join('、') || '未知'
}
function displayTime(card: ElectronicCardRecord) {
  const qso = card.identity.qso
  return displayTimeText(displayQsoTime(qso?.qsoDate, qso?.timeOn, timeZone.value))
}
function remove(cardId: string) {
  if (!locked.value) selected.value = selected.value.filter((item) => item.card.cardId !== cardId)
}
function addCards(candidates: SelectableCandidate[]) {
  if (locked.value) return
  error.value = ''
  const additions = candidates.filter(({ card }) => !selectedById.value.has(card.cardId))
  if (selected.value.length + additions.length > maxBatch) {
    error.value = `每批最多发送 ${maxBatch} 张电子卡，请减少已选数量后再选择。`
    return
  }
  selected.value.push(
    ...additions.map((candidate) => ({
      ...candidate,
      address: candidate.selection.suggestedRecipientAddress ?? '',
      confirmed: false,
      duplicateRisk: false,
    })),
  )
}
function selectPage(checked: boolean) {
  if (locked.value) return
  if (checked) addCards(selectable.value)
  else selected.value = selected.value.filter(({ card }) => !pageIds.value.includes(card.cardId))
}
function selectCard(candidate: EqslSendCandidate, event: Event) {
  const input = event.currentTarget
  if (!(input instanceof HTMLInputElement)) return
  const id = candidate.card.cardId
  if (input.checked && isSelectable(candidate)) addCards([candidate])
  else if (!input.checked) remove(id)
  input.checked = selectedById.value.has(id)
}
function chooseTemplate(value: { id: string; name: string }) {
  if (locked.value) return
  mailTemplate.value = value
  showTemplate.value = false
}
function changeAddress(cardId: string, value: string) {
  if (locked.value) return
  const item = selectedById.value.get(cardId)
  if (item && item.address !== value) {
    item.address = value
    item.confirmed = false
  }
}
function confirmRecipients(confirmed: boolean) {
  if (locked.value) return
  for (const item of filledRecipients.value) item.confirmed = confirmed
}
function openRecipientProfile(item: SelectedCard) {
  const { recipientProfileId, recipientSubject } = item.selection
  const route = recipientProfileId
    ? { name: 'QslSharedProfileDetail', params: { profileId: recipientProfileId } }
    : {
        name: 'QslSharedProfiles',
        query: { subject: recipientSubject || item.card.identity.calls[0] },
      }
  window.open(router.resolve(route).href, '_blank', 'noopener')
}

function openQrzSettings(message: string) {
  Dialog.warning({
    title: '请核对 QRZ 查询设置',
    description: message,
    confirmText: '前往呼号档案',
    cancelText: '取消',
    showCancel: true,
    onConfirm: () => {
      const route = router.resolve({ name: 'QslSharedProfiles', query: { qrz: '1' } })
      window.open(route.href, '_blank', 'noopener')
    },
  })
}

async function getEmails() {
  if (locked.value || !emailSubjects.value.length) return
  error.value = ''
  const session = await qrzSession.run(eqslQrzApi.webSession)
  if (!session) {
    const failure = qrzSession.failure.value
    if (failure?.forbidden) error.value = failure.message
    else if (failure) openQrzSettings(failure.message)
    return
  }
  if (locked.value || !emailSubjects.value.length) return
  if (
    session.method === 'XML'
      ? !session.xmlAvailable
      : !session.webConfigured || session.auditPending
  ) {
    openQrzSettings(
      session.method === 'XML'
        ? 'QRZ 官方 XML 查询尚未就绪，请联系超级管理员核对全站凭据。'
        : '请在呼号档案中配置或更新「我的 QRZ 网页会话」。',
    )
    return
  }
  const subjects = emailSubjects.value
  Dialog.warning({
    title: `获取 ${subjects.length} 个呼号的电子邮箱？`,
    description: '使用 QRZ 正式邮箱字段自动基本建档，取得的邮箱会填入已选卡片。',
    confirmText: '获取电子邮箱',
    cancelText: '取消',
    showCancel: true,
    onConfirm: () => {
      if (!locked.value) void fillEmails(subjects, session)
    },
  })
}

async function fillEmails(subjects: string[], session: QrzWebSession) {
  await emailBatch.run(
    subjects,
    session.method === 'WEB' ? session.batchIntervalSeconds : 0,
    ({ subject, contact, message, paused, failure }) => {
      if (paused && !failure?.forbidden) openQrzSettings(message)
      if (!contact?.email) return
      for (const item of selected.value) {
        if (item.address.trim() || item.selection.recipientSubject !== subject) continue
        item.address = contact.email
        item.confirmed = false
        item.selection = { ...item.selection, recipientProfileId: contact.profileId }
      }
    },
  )
}

async function prepare() {
  if (!canPrepare.value) return
  busy.value = true
  error.value = ''
  try {
    if (!pending.value) {
      const body = {
        mailTemplateId: mailTemplate.value!.id,
        items: selected.value.map(({ card, selection, address, duplicateRisk }) => ({
          cardId: card.cardId,
          version: selection.version,
          businessRevision: selection.businessRevision,
          recipientAddress: address.trim(),
          confirmDuplicateRisk: duplicateRisk,
        })),
      }
      pending.value = { ...body, requestId: submission.forBody(body) }
    }
    const task = await eqslDeliveryApi.prepareSend(props.instance.callsignId, pending.value)
    finished.value = true
    pending.value = undefined
    uncertain.value = false
    busy.value = false
    await router.push({
      name: 'QslEqslTask',
      params: { taskId: task.taskId },
      query: { callsignId: props.instance.callsignId },
    })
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
    <VAlert v-if="!canRead" :closable="false" type="info" title="当前无电子卡发卡权限" />
    <template v-else>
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
        description="重试将核对同一任务并使用原发送内容。"
      />
      <VCard :body-class="['!qsl-p-0']">
        <template #header>
          <ListCardHeader title="选择已制成的电子卡">
            <form class="qsl-list-toolbar" @submit.prevent="search">
              <ListFilterToggle v-model:active="showSent">显示已发卡</ListFilterToggle>
              <HeaderSearchField
                v-model="keyword"
                label="搜索电子卡"
                placeholder="搜索呼号或卡片编号"
              />
              <VButton @click="search">查询电子卡</VButton>
            </form>
          </ListCardHeader>
        </template>
        <RequestState
          :loading="cards.loading.value"
          :failure="cards.failure.value"
          @retry="loadCards"
        />
        <template v-if="cards.data.value">
          <VEmpty
            v-if="!records.length"
            title="没有符合条件的电子卡"
            message="请先制卡或调整查询条件。"
          >
            <template #actions>
              <VButton :route="{ name: 'QslEqslBuild', query: { callsignId: instance.callsignId } }"
                >去制卡</VButton
              >
            </template>
          </VEmpty>
          <div v-else class="qsl-table-scroll">
            <table class="qsl-data-table qsl-min-w-[760px]">
              <thead>
                <tr>
                  <PageSelectionHeader
                    :ids="pageIds"
                    :selected="selectedIds"
                    :disabled="locked"
                    @change="selectPage"
                  />
                  <th scope="col">对方呼号</th>
                  <th scope="col">收件邮箱</th>
                  <th scope="col">通联时间（{{ timeLabel }}）</th>
                  <th scope="col">卡图模板</th>
                  <th scope="col">发卡状态</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="candidate in records" :key="candidate.card.cardId">
                  <td>
                    <input
                      type="checkbox"
                      :aria-label="`选择 ${displayCall(candidate.card)}`"
                      :checked="selectedById.has(candidate.card.cardId)"
                      :disabled="locked || !isSelectable(candidate)"
                      @change="selectCard(candidate, $event)"
                    />
                  </td>
                  <td>
                    <RouterLink
                      class="qsl-font-medium qsl-underline qsl-underline-offset-2"
                      :to="{
                        name: 'QslEqslCardDetail',
                        params: { cardId: candidate.card.cardId },
                        query: { callsignId: instance.callsignId },
                      }"
                      >{{ displayCall(candidate.card) }}</RouterLink
                    >
                  </td>
                  <td class="qsl-max-w-xs qsl-break-words">
                    {{
                      (selectedById.get(candidate.card.cardId)?.address ??
                        candidate.selection?.suggestedRecipientAddress) ||
                      (isSelectable(candidate) ? '待填写' : '—')
                    }}
                  </td>
                  <td class="qsl-whitespace-nowrap qsl-tabular-nums">
                    {{ displayTime(candidate.card) }}
                  </td>
                  <td>{{ candidate.card.electronic.templateName }}</td>
                  <td>
                    <p>{{ electronicCardStatus(candidate.card) }}</p>
                    <p class="qsl-text-gray-500">
                      {{
                        candidate.selection?.unavailableReason ||
                        electronicAttemptStatus(candidate.card)
                      }}
                    </p>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </template>
        <template v-if="cards.data.value" #footer>
          <ListPagination
            :page="page"
            :size="cards.data.value.size"
            :total="cards.data.value.total"
            @change="page = $event"
          />
        </template>
      </VCard>
      <VCard v-if="selected.length" title="邮件模板与逐卡收件人">
        <div class="qsl-space-y-4">
          <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
            <VButton :disabled="locked" @click="showTemplate = !showTemplate"
              >邮件模板：{{ mailTemplate?.name || '请选择' }}</VButton
            >
            <VButton
              :disabled="locked || !emailSubjects.length"
              :loading="qrzSession.loading.value || emailBatch.running.value"
              @click="getEmails"
              >获取电子邮箱</VButton
            >
          </div>
          <EqslSendTemplatePicker
            v-if="showTemplate"
            :callsign-id="instance.callsignId"
            kind="mail"
            :disabled="locked"
            @select="chooseTemplate"
            @access-denied="(failure) => emit('access-denied', failure)"
          />
          <p class="qsl-text-sm qsl-text-gray-600">
            已选 {{ selected.length }} / {{ maxBatch }} 张。手动填写的邮箱仅用于本次发送。
          </p>
          <div v-if="emailBatch.total.value" class="qsl-space-y-2">
            <p role="status" class="qsl-text-sm">
              {{ emailBatch.paused.value ? '获取邮箱已暂停' : '获取电子邮箱' }} · 已处理
              {{ emailBatch.results.value.length }} / {{ emailBatch.total.value }} 个呼号
            </p>
            <ul class="qsl-max-h-40 qsl-overflow-y-auto qsl-text-sm">
              <li
                v-for="result in emailBatch.results.value"
                :key="result.subject"
                class="qsl-break-words"
              >
                <strong>{{ result.subject }}</strong> {{ result.message }}
              </li>
            </ul>
          </div>
          <div class="qsl-table-scroll">
            <table class="qsl-data-table qsl-min-w-[720px]">
              <thead>
                <tr>
                  <th scope="col">对方呼号</th>
                  <th scope="col">收件邮箱</th>
                  <PageSelectionHeader
                    label="批量确认收件邮箱"
                    :ids="filledRecipientIds"
                    :selected="confirmedRecipientIds"
                    :disabled="locked"
                    @change="confirmRecipients"
                  />
                  <th scope="col">操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="item in selected" :key="item.card.cardId">
                  <td>
                    <strong>{{ displayCall(item.card) }}</strong>
                    <p class="qsl-whitespace-nowrap qsl-text-gray-500">
                      {{ displayTime(item.card) }}
                    </p>
                  </td>
                  <td class="qsl-min-w-[16rem]">
                    <FormKit
                      :model-value="item.address"
                      type="email"
                      :aria-label="`${displayCall(item.card)}的收件邮箱`"
                      :disabled="locked"
                      @update:model-value="
                        (value: unknown) => changeAddress(item.card.cardId, String(value ?? ''))
                      "
                    />
                    <p
                      v-if="!item.address.trim() && !item.selection.recipientSubject"
                      class="qsl-text-xs qsl-text-gray-500"
                    >
                      尚无可查询的档案主体，请手动填写邮箱。
                    </p>
                  </td>
                  <td>
                    <FormKit
                      v-model="item.confirmed"
                      type="checkbox"
                      label="已核对收件邮箱"
                      :disabled="locked || !item.address.trim()"
                    />
                    <FormKit
                      v-if="item.selection.duplicateRiskRequired"
                      v-model="item.duplicateRisk"
                      type="checkbox"
                      label="历史发送结果未知，已确认可能重复投递"
                      :disabled="locked"
                    />
                  </td>
                  <td>
                    <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
                      <VButton
                        size="sm"
                        title="在新标签页打开呼号档案"
                        @click="openRecipientProfile(item)"
                        >呼号档案</VButton
                      >
                      <VButton size="sm" :disabled="locked" @click="remove(item.card.cardId)"
                        >移除选择</VButton
                      >
                    </div>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
          <VButton type="secondary" :disabled="!canPrepare" :loading="busy" @click="prepare">
            {{ pending ? '核对并重试原任务' : '生成待确认发卡任务' }}
          </VButton>
        </div>
      </VCard>
      <EqslTaskList
        :callsign-id="instance.callsignId"
        kind="SEND"
        @access-denied="(failure) => emit('access-denied', failure)"
      />
    </template>
  </div>
</template>
