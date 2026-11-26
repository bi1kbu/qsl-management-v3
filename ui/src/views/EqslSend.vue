<script setup lang="ts">
import { VAlert, VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, ref, shallowRef, watch } from 'vue'
import { useRouter } from 'vue-router'
import { writeFailure, type CallsignInstance, type RequestFailure } from '../api'
import {
  cardRecordsApi,
  electronicCardStatus,
  isElectronicCard,
  type CardRecord,
  type ElectronicCardRecord,
} from '../card-records-api'
import type { Page } from '../card-api'
import { eqslDeliveryApi, type EqslCard, type EqslSendInput } from '../eqsl-delivery-api'
import { commandMustKeepOriginal } from '../received-card-api'
import { createSubmission } from '../submission'
import { displayQsoTime, displayTimeText } from '../time-display'
import { useScopedRequest } from '../use-scoped-request'
import { useTimeDisplay } from '../use-time-display'
import { useUnsavedForm } from '../use-unsaved-form'
import EqslRecipientInput from '../components/EqslRecipientInput.vue'
import EqslSendTemplatePicker from '../components/EqslSendTemplatePicker.vue'
import EqslTaskList from '../components/EqslTaskList.vue'
import HeaderSearchField from '../components/HeaderSearchField.vue'
import ListCardHeader from '../components/ListCardHeader.vue'
import ListPagination from '../components/ListPagination.vue'
import RequestState from '../components/RequestState.vue'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const router = useRouter()
const { timeZone } = useTimeDisplay()
const canRead = computed(() => {
  const permissions = props.instance.permissions
  return (
    permissions.p03Operate ||
    permissions.p03Manage ||
    permissions.canContinueCards ||
    permissions.canManageExistingCards
  )
})
const cards = useScopedRequest<Page<CardRecord>>()
const selection = useScopedRequest<EqslCard>()
const page = ref(1)
const keyword = ref('')
const applied = ref('')
const showSent = ref(false)
const selected = ref<
  { card: EqslCard; address: string; confirmed: boolean; duplicateRisk: boolean }[]
>([])
const mailTemplate = ref<{ id: string; name: string }>()
const showTemplate = ref(false)
const error = ref('')
const busy = ref(false)
const finished = ref(false)
const pending = shallowRef<EqslSendInput>()
const uncertain = ref(false)
const submission = createSubmission()
const locked = computed(
  () => !canRead.value || busy.value || selection.loading.value || Boolean(pending.value),
)
const canPrepare = computed(
  () =>
    canRead.value &&
    !busy.value &&
    !selection.loading.value &&
    (Boolean(pending.value) ||
      (Boolean(mailTemplate.value) &&
        selected.value.length > 0 &&
        selected.value.every(
          ({ card, address, confirmed, duplicateRisk }) =>
            confirmed && address.trim() && (!hadUnknown(card) || duplicateRisk),
        ))),
)
useUnsavedForm(
  computed(
    () => !finished.value && Boolean(selected.value.length || mailTemplate.value || pending.value),
  ),
  busy,
)
const loadCards = () =>
  canRead.value
    ? cards.run(() =>
        cardRecordsApi.list(
          props.instance.callsignId,
          page.value,
          { keyword: applied.value },
          { deliveryForm: 'ELECTRONIC', unsentOnly: !showSent.value },
        ),
      )
    : cards.clear()
watch([page, canRead], loadCards, { immediate: true })
watch(showSent, firstPage)
watch([cards.failure, selection.failure], (failures) => {
  for (const failure of failures) if (failure?.forbidden) emit('access-denied', failure)
})
const records = computed(() => cards.data.value?.items.filter(isElectronicCard) ?? [])
function search() {
  applied.value = keyword.value
  firstPage()
}
function firstPage() {
  if (page.value !== 1) page.value = 1
  else void loadCards()
}
function hadUnknown(card: EqslCard) {
  return card.attempts.some((attempt) => attempt.state === 'UNKNOWN')
}
function isSelected(cardId: string) {
  return selected.value.some((item) => item.card.cardId === cardId)
}
function remove(cardId: string) {
  if (!locked.value) selected.value = selected.value.filter((item) => item.card.cardId !== cardId)
}
async function select(record: ElectronicCardRecord) {
  if (locked.value) return
  error.value = ''
  if (isSelected(record.cardId)) {
    remove(record.cardId)
    return
  }
  if (selected.value.length >= 100) {
    error.value = '每批最多发送 100 张电子卡。'
    return
  }
  const card = await selection.run(() =>
    eqslDeliveryApi.card(props.instance.callsignId, record.cardId),
  )
  if (!card) {
    error.value = selection.failure.value?.message ?? ''
    return
  }
  if (!card.canSend || !card.currentSnapshot.image.url) {
    error.value =
      card.currentSnapshot.image.unavailableReason || '此卡目前无法发送，请查看卡片详情。'
    return
  }
  selected.value.push({ card, address: '', confirmed: false, duplicateRisk: false })
}
function chooseTemplate(value: { id: string; name: string }) {
  if (locked.value) return
  mailTemplate.value = value
  showTemplate.value = false
}
function changeAddress(index: number, value: string) {
  if (locked.value) return
  const item = selected.value[index]
  if (item) {
    item.address = value
    item.confirmed = false
  }
}
async function prepare() {
  if (!canPrepare.value) return
  busy.value = true
  error.value = ''
  try {
    if (!pending.value) {
      const body = {
        mailTemplateId: mailTemplate.value!.id,
        items: selected.value.map(({ card, address, duplicateRisk }) => ({
          cardId: card.cardId,
          version: card.version,
          businessRevision: card.businessRevision,
          recipientAddress: address,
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
              <HeaderSearchField
                v-model="keyword"
                label="搜索电子卡"
                placeholder="搜索呼号或卡片编号"
              />
              <VButton @click="search">查询电子卡</VButton>
            </form>
            <FormKit v-model="showSent" type="checkbox" label="显示已发卡" />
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
          <ul v-else class="qsl-divide-y qsl-divide-gray-100">
            <li v-for="card in records" :key="card.cardId" class="qsl-list-row">
              <div class="qsl-min-w-0 qsl-flex-1 qsl-text-sm">
                <strong>{{ card.identity.calls.join('、') || '对方呼号未知' }}</strong>
                <p>
                  {{
                    displayTimeText(
                      displayQsoTime(
                        card.identity.qso?.qsoDate,
                        card.identity.qso?.timeOn,
                        timeZone,
                      ),
                    )
                  }}
                  · {{ card.electronic.templateName }} · {{ electronicCardStatus(card) }}
                </p>
              </div>
              <VButton
                size="sm"
                :disabled="
                  locked ||
                  card.electronic.voided ||
                  card.auditPending ||
                  card.electronic.lastAttempt === 'SENDING'
                "
                @click="select(card)"
                >{{ isSelected(card.cardId) ? '取消选择' : '选择此卡' }}</VButton
              >
            </li>
          </ul>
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
          <VButton :disabled="locked" @click="showTemplate = !showTemplate"
            >邮件模板：{{ mailTemplate?.name || '请选择' }}</VButton
          >
          <EqslSendTemplatePicker
            v-if="showTemplate"
            :callsign-id="instance.callsignId"
            kind="mail"
            :disabled="locked"
            @select="chooseTemplate"
            @access-denied="(failure) => emit('access-denied', failure)"
          />
          <p class="qsl-text-sm qsl-text-gray-600">
            已选 {{ selected.length }} / 100 张。每封邮件附上对应的已制成卡图。
          </p>
          <ol class="qsl-divide-y qsl-divide-gray-100">
            <li
              v-for="(item, index) in selected"
              :key="item.card.cardId"
              class="qsl-space-y-2 qsl-py-3"
            >
              <div class="qsl-flex qsl-flex-wrap qsl-items-center qsl-justify-between qsl-gap-2">
                <strong class="qsl-text-sm">
                  {{ index + 1 }}. {{ item.card.qso.call || '对方呼号未知' }} ·
                  {{
                    displayTimeText(
                      displayQsoTime(item.card.qso.qsoDate, item.card.qso.timeOn, timeZone),
                    )
                  }}
                </strong>
                <VButton size="sm" :disabled="locked" @click="remove(item.card.cardId)"
                  >移除选择</VButton
                >
              </div>
              <EqslRecipientInput
                :callsign-id="instance.callsignId"
                :callsign="item.card.qso.call"
                :model-value="item.address"
                :disabled="locked"
                @update:model-value="(value) => changeAddress(index, value)"
                @access-denied="(failure) => emit('access-denied', failure)"
              />
              <FormKit
                v-model="item.confirmed"
                type="checkbox"
                label="已核对本张卡片的收件邮箱"
                :disabled="locked || !item.address.trim()"
              />
              <FormKit
                v-if="hadUnknown(item.card)"
                v-model="item.duplicateRisk"
                type="checkbox"
                label="历史发送结果未知，已确认可能重复投递"
                :disabled="locked"
              />
            </li>
          </ol>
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
