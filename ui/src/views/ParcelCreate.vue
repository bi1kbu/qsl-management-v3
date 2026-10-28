<script setup lang="ts">
import { VAlert, VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { writeFailure, type CallsignInstance, type RequestFailure } from '../api'
import { cardApi, type Card, type CardSummary, type Page } from '../card-api'
import { parcelApi } from '../parcel-api'
import { emptyPostalContact, parcelCardHints, postalContact } from '../parcel-form'
import { cardActionAllowed, cardStageText, cardTypeText } from '../card-presentation'
import ListPagination from '../components/ListPagination.vue'
import PostalContactFields from '../components/PostalContactFields.vue'
import ParcelAddressPicker from '../components/ParcelAddressPicker.vue'
import RequestState from '../components/RequestState.vue'
import { createSubmission } from '../submission'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const router = useRouter()
const page = ref(1)
const cards = useScopedRequest<Page<CardSummary>>()
const selected = ref<Card>()
const contact = ref(emptyPostalContact())
const recipientCallsign = ref('')
const selectedHints = computed(() => (selected.value ? parcelCardHints(selected.value) : null))
const checking = ref(false)
const addressChecking = ref(false)
const saving = ref(false)
const saved = ref(false)
const error = ref('')
const needsReload = ref(false)
const busy = computed(() => checking.value || saving.value || addressChecking.value)
const dirty = computed(
  () =>
    !saved.value &&
    (Boolean(selected.value) ||
      Boolean(recipientCallsign.value) ||
      Object.values(contact.value).some(Boolean)),
)
const submission = createSubmission()
useUnsavedForm(dirty, busy)
const load = () => cards.run(() => cardApi.cards(props.instance.callsignId, page.value))
watch(page, load, { immediate: true })
watch(cards.failure, (failure) => {
  if (failure?.forbidden) emit('access-denied', failure)
})

function fail(cause: unknown) {
  const failure = writeFailure(cause)
  error.value = failure.message
  if (failure.forbidden) emit('access-denied', failure)
}

async function select(cardId: string) {
  if (busy.value) return
  checking.value = true
  error.value = ''
  try {
    const [card, delivery, actions] = await Promise.all([
      cardApi.card(props.instance.callsignId, cardId),
      parcelApi.forCard(props.instance.callsignId, cardId),
      cardApi.actions(props.instance.callsignId, cardId),
    ])
    if (card.type === 'EYEBALL_OFFLINE') {
      error.value = '线下眼球卡只办理面交，请在卡片详情核对面交事实。'
      return
    }
    if (delivery.parcel) {
      error.value = '此卡已经入包，请在包裹投递中查看已有包裹。'
      return
    }
    if (!cardActionAllowed(actions, 'PACK', card.version)) {
      error.value = actions.blocking || '此卡当前不能打包，请先在卡片详情核对可用操作。'
      return
    }
    selected.value = card
    const hints = parcelCardHints(card)
    if (!Object.values(contact.value).some(Boolean)) {
      contact.value = {
        ...emptyPostalContact(),
        address:
          hints.addressCandidates.length === 1 ? (hints.addressCandidates[0]?.address ?? '') : '',
      }
    }
    recipientCallsign.value = hints.recipientCallsign
    needsReload.value = false
  } catch (cause) {
    fail(cause)
  } finally {
    checking.value = false
  }
}

function chooseAddress(address: string) {
  if (busy.value || needsReload.value) return
  contact.value = { ...contact.value, address }
}

watch(
  () => route.query.cardId,
  (cardId) => {
    if (typeof cardId === 'string' && props.instance.permissions.p03Operate) select(cardId)
  },
  { immediate: true },
)

async function save() {
  if (busy.value || needsReload.value || !selected.value || !props.instance.permissions.p03Operate)
    return
  saving.value = true
  error.value = ''
  try {
    const body = {
      cardId: selected.value.cardId,
      cardVersion: selected.value.version,
      recipientCallsign: recipientCallsign.value,
      ...postalContact(contact.value),
    }
    const parcel = await parcelApi.create(props.instance.callsignId, {
      ...body,
      requestId: submission.forBody(body),
    })
    saved.value = true
    saving.value = false
    await router.push({
      name: 'QslParcelDetail',
      params: { parcelId: parcel.parcelId },
      query: { callsignId: props.instance.callsignId },
    })
  } catch (cause) {
    const failure = writeFailure(cause)
    fail(cause)
    needsReload.value = failure.status === 409
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <div class="qsl-space-y-4">
    <VAlert
      v-if="error"
      :closable="false"
      type="error"
      title="打包未完成，请核对"
      :description="error"
    />
    <VAlert
      v-if="!instance.permissions.p03Operate"
      :closable="false"
      type="info"
      title="当前业务无操作权限"
      description="可从包裹投递查看已有包裹。"
    />
    <template v-else>
      <VCard v-if="!selected" title="选择一张已制卡卡片">
        <RequestState
          :loading="cards.loading.value || checking"
          :failure="cards.failure.value"
          @retry="load"
        />
        <template v-if="cards.data.value">
          <VEmpty
            v-if="!cards.data.value.items.length"
            title="此页没有卡片"
            message="请先完成制卡，再选择卡片打包。"
          />
          <div v-else class="qsl-overflow-x-auto">
            <table
              class="qsl-w-full qsl-min-w-[680px] qsl-border-collapse qsl-text-left qsl-text-xs"
            >
              <thead class="qsl-border-b qsl-bg-gray-50 qsl-text-gray-500">
                <tr>
                  <th class="qsl-px-4 qsl-py-3">卡片编号</th>
                  <th class="qsl-px-4 qsl-py-3">卡款</th>
                  <th class="qsl-px-4 qsl-py-3">制作状态</th>
                  <th class="qsl-px-4 qsl-py-3">操作</th>
                </tr>
              </thead>
              <tbody class="qsl-divide-y qsl-divide-gray-100 qsl-text-gray-700">
                <tr v-for="card in cards.data.value.items" :key="card.cardId">
                  <td class="qsl-break-all qsl-px-4 qsl-py-3">{{ card.cardId }}</td>
                  <td class="qsl-px-4 qsl-py-3">
                    {{ card.designName }} · {{ cardTypeText(card.type) }}
                  </td>
                  <td class="qsl-px-4 qsl-py-3">{{ cardStageText(card) }}</td>
                  <td class="qsl-px-4 qsl-py-3">
                    <VButton
                      size="sm"
                      :disabled="busy || card.type === 'EYEBALL_OFFLINE'"
                      @click="select(card.cardId)"
                      >{{ card.type === 'EYEBALL_OFFLINE' ? '仅面交' : '核对打包资格' }}</VButton
                    >
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
          <ListPagination
            :page="page"
            :size="cards.data.value.size"
            :total="cards.data.value.total"
            @change="page = $event"
          />
        </template>
      </VCard>
      <VCard v-else title="核对直邮收件资料">
        <p class="qsl-mb-4 qsl-break-all qsl-text-sm qsl-text-gray-600">
          卡片：{{ selected.cardId }} · 卡面完整呼号：{{
            selectedHints?.fullCallsign ||
            selected.qsoSnapshots.map((qso) => qso.call || '缺项').join('、') ||
            '未记录'
          }}
        </p>
        <VAlert
          v-if="selectedHints?.callsignStatus !== 'CONSISTENT'"
          class="qsl-mb-4"
          :closable="false"
          type="info"
          title="请人工确认最终接收主呼号"
          :description="
            selectedHints?.callsignStatus === 'MISSING'
              ? '卡片中至少一条通联缺少对方完整呼号，因此没有预填主呼号。请依据实际收件人填写。'
              : '卡片中通联的对方完整呼号不一致，因此没有预填主呼号。请依据实际收件人填写。'
          "
        />
        <VCard v-if="(selectedHints?.addressCandidates.length ?? 0) > 1" title="卡面邮寄地址候选">
          <p class="qsl-mb-3 qsl-text-sm qsl-text-gray-600">
            卡片快照含多个不同地址。请明确选择实际收件地址；当前收件资料保持不变，选择候选会替换通信地址。
          </p>
          <div class="qsl-space-y-2">
            <div
              v-for="candidate in selectedHints?.addressCandidates"
              :key="candidate.address"
              class="qsl-flex qsl-flex-wrap qsl-items-start qsl-gap-2"
            >
              <VButton
                size="sm"
                :disabled="busy || needsReload"
                @click="chooseAddress(candidate.address)"
                >采用此地址</VButton
              >
              <span
                class="qsl-min-w-0 qsl-flex-1 qsl-whitespace-pre-wrap qsl-break-words qsl-text-sm"
                >{{ candidate.address }}</span
              >
              <span class="qsl-text-xs qsl-text-gray-500"
                >QSO {{ candidate.qsoIds.join('、') }}</span
              >
            </div>
          </div>
        </VCard>
        <form @submit.prevent="save">
          <FormKit
            v-model="recipientCallsign"
            type="text"
            label="最终接收主呼号"
            validation="required"
            maxlength="64"
            :disabled="busy || needsReload"
            :delay="0"
            help="请确认实际收卡人的主呼号。前缀、多段或其他后缀形式须人工填写；卡面完整呼号不变。换卡或修改主呼号会保留已填收件资料，请重新核对。"
          />
          <ParcelAddressPicker
            v-model="contact"
            :card-id="selected.cardId"
            :recipient-callsign="recipientCallsign"
            :disabled="checking || saving || needsReload"
            @busy="addressChecking = $event"
            @access-denied="(failure) => emit('access-denied', failure)"
          />
          <PostalContactFields v-model="contact" :disabled="busy || needsReload" />
          <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
            <VButton
              type="secondary"
              :loading="saving"
              :disabled="busy || needsReload"
              @click="save"
              >创建直邮包裹</VButton
            >
            <VButton :disabled="busy" @click="selected = undefined">重新选择卡片</VButton>
          </div>
        </form>
      </VCard>
      <VButton :route="{ name: 'QslParcels', query: { callsignId: instance.callsignId } }">
        查看包裹投递
      </VButton>
    </template>
  </div>
</template>
