<script setup lang="ts">
import {
  Dialog,
  Toast,
  VAlert,
  VButton,
  VCard,
  VDescription,
  VDescriptionItem,
} from '@halo-dev/components'
import { computed, nextTick, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { writeFailure, type CallsignInstance, type QsoInput, type RequestFailure } from '../api'
import { cardApi, type Card, type CardSummary, type CardActions } from '../card-api'
import { cardActionAllowed, cardStageText, cardSummary } from '../card-presentation'
import AuditPendingNotice from '../components/AuditPendingNotice.vue'
import EyeballFieldsForm from '../components/EyeballFieldsForm.vue'
import { eyeballApi, type EyeballFields } from '../eyeball-api'
import { eyeballFormErrors, eyeballOccasionErrors } from '../eyeball-form'
import QsoFieldsForm from '../components/QsoFieldsForm.vue'
import QsoIncompleteNotice from '../components/QsoIncompleteNotice.vue'
import RequestState from '../components/RequestState.vue'
import { qsoFormErrors, qsoMissingFields, qsoToForm } from '../qso-form'
import { cardListQuery } from '../card-navigation'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const router = useRouter()
const cardId = computed(() => String(route.params.cardId))
const content = useScopedRequest<Card>()
const status = useScopedRequest<CardSummary>()
const actions = useScopedRequest<CardActions>()
const form = ref<QsoInput>()
const eyeballForm = ref<EyeballFields>()
const occasion = ref('')
const editedContent = computed(() =>
  eyeballForm.value ? { fields: eyeballForm.value, occasion: occasion.value } : form.value,
)
const selectedQsoId = ref('')
const baseline = ref('')
const dirty = computed(
  () =>
    !!(eyeballForm.value || form.value) && JSON.stringify(editedContent.value) !== baseline.value,
)
const saving = ref(false)
const retrying = ref(false)
const needsReload = ref(false)
const errors = ref<string[]>([])
const errorsElement = ref<HTMLElement>()
const busy = computed(() => saving.value || retrying.value)
const loading = computed(
  () => content.loading.value || status.loading.value || actions.loading.value,
)
const canEdit = computed(
  () =>
    props.instance.permissions.canContinueCards &&
    !!status.data.value &&
    cardActionAllowed(actions.data.value, 'EDIT', status.data.value.version) &&
    !needsReload.value &&
    !loading.value &&
    !busy.value,
)
useUnsavedForm(dirty, busy)
watch([content.failure, status.failure, actions.failure], (values) => {
  for (const value of values) {
    if (value?.forbidden) emit('access-denied', value)
  }
})

function accept(card: Card) {
  content.data.value = card
  status.data.value = cardSummary(card)
  const snapshot =
    card.qsoSnapshots.find((qso) => qso.qsoId === selectedQsoId.value) ?? card.qsoSnapshots[0]
  selectedQsoId.value = snapshot?.qsoId ?? ''
  form.value = snapshot ? qsoToForm(snapshot) : undefined
  eyeballForm.value = card.eyeball ? { ...card.eyeball.fields } : undefined
  occasion.value = card.eyeball?.occasion || ''
  baseline.value = JSON.stringify(editedContent.value)
  needsReload.value = false
}

function chooseSnapshot(qsoId: string) {
  const card = content.data.value
  const snapshot = card?.qsoSnapshots.find((qso) => qso.qsoId === qsoId)
  if (!snapshot || qsoId === selectedQsoId.value || busy.value) return
  const select = () => {
    selectedQsoId.value = qsoId
    form.value = qsoToForm(snapshot)
    baseline.value = JSON.stringify(form.value)
    errors.value = []
  }
  if (!dirty.value) {
    select()
    return
  }
  Dialog.warning({
    title: '放弃当前通联的未保存更正？',
    description: '切换通联将丢弃当前表单中的未保存输入。',
    confirmText: '放弃并切换',
    cancelText: '继续编辑',
    showCancel: true,
    onConfirm: select,
  })
}

async function load() {
  form.value = undefined
  eyeballForm.value = undefined
  status.clear()
  actions.clear()
  const record = await content.run(() => cardApi.card(props.instance.callsignId, cardId.value))
  if (record) {
    accept(record)
    errors.value = []
    await actions.run(() => cardApi.actions(props.instance.callsignId, cardId.value))
  } else if (content.failure.value && !content.failure.value.forbidden) {
    await status.run(() => cardApi.cardStatus(props.instance.callsignId, cardId.value))
  }
}
watch(cardId, load, { immediate: true })

function reload() {
  if (dirty.value) {
    Dialog.warning({
      title: '重新读取已保存卡片？',
      description: '将以服务器当前卡片替换尚未保存的输入，请先保留需要核对的内容。',
      confirmText: '重新读取',
      cancelText: '保留输入',
      showCancel: true,
      onConfirm: load,
    })
  } else void load()
}

async function showErrors(messages: string[]) {
  errors.value = messages
  await nextTick()
  errorsElement.value?.focus()
}

async function fail(cause: unknown) {
  const failure = writeFailure(cause)
  needsReload.value =
    failure.status === 409 || failure.status === undefined || failure.status >= 500
  await showErrors([
    failure.status === 409
      ? `${failure.message} 输入已保留，请重新读取后再核对。`
      : failure.message,
  ])
  if (failure.forbidden) emit('access-denied', failure)
  else if (failure.status === undefined || failure.status >= 500) {
    await status.run(() => cardApi.cardStatus(props.instance.callsignId, cardId.value))
  }
}

async function save(confirmedInput?: string) {
  if (!canEdit.value || !content.data.value) return
  if (eyeballForm.value && content.data.value.eyeball) {
    const validation = [
      ...eyeballFormErrors(eyeballForm.value),
      ...eyeballOccasionErrors(content.data.value.eyeball.kind, occasion.value),
    ]
    if (validation.length) {
      await showErrors(validation)
      return
    }
    saving.value = true
    let saved = false
    try {
      accept(
        await eyeballApi.updateCard(props.instance.callsignId, cardId.value, {
          version: content.data.value.version,
          fields: { ...eyeballForm.value },
          occasion: content.data.value.type === 'EYEBALL_OFFLINE' ? occasion.value : null,
        }),
      )
      saved = true
    } catch (cause) {
      await fail(cause)
    } finally {
      saving.value = false
    }
    if (saved) {
      Toast.success('眼球卡内容已保存，来源记录保持不变。')
      await router.push({
        name: 'QslCardDetail',
        params: { cardId: cardId.value },
        query: { callsignId: props.instance.callsignId, ...cardListQuery(route.query) },
      })
    }
    return
  }
  if (!form.value) return
  const validation = qsoFormErrors(form.value, true)
  if (validation.length) {
    await showErrors(validation)
    return
  }
  const missing = qsoMissingFields(form.value)
  const confirmationKey = JSON.stringify([
    props.instance.callsignId,
    cardId.value,
    content.data.value.version,
    form.value,
  ])
  if (missing.length && confirmedInput !== confirmationKey) {
    Dialog.warning({
      title: '确认保留缺项并保存？',
      description: `以下最低资料仍未填写：${missing.join(' ')} 未知资料可保留为空，本次保存不会补造这些内容。`,
      confirmText: '保留缺项并保存',
      cancelText: '返回核对',
      showCancel: true,
      onConfirm: () => save(confirmationKey),
    })
    return
  }
  saving.value = true
  let saved = false
  try {
    accept(
      await cardApi.updateCardQso(props.instance.callsignId, cardId.value, selectedQsoId.value, {
        ...form.value,
        version: content.data.value.version,
        confirmIncomplete: missing.length > 0,
      }),
    )
    saved = true
  } catch (cause) {
    await fail(cause)
  } finally {
    saving.value = false
  }
  if (saved) {
    Toast.success('卡片内容已保存，原始通联保持不变。')
    await router.push({
      name: 'QslCardDetail',
      params: { cardId: cardId.value },
      query: { callsignId: props.instance.callsignId, ...cardListQuery(route.query) },
    })
  }
}

async function retryAudit() {
  if (busy.value || loading.value || !props.instance.permissions.p03AuditRecovery) return
  retrying.value = true
  try {
    status.data.value = await cardApi.retryCardAudit(props.instance.callsignId, cardId.value)
    Toast.success('审计已补记。')
    if (dirty.value) {
      needsReload.value = true
      await showErrors(['审计已补记，输入仍保留。请重新读取实际卡片并核对后再继续。'])
    } else await load()
  } catch (cause) {
    await fail(cause)
  } finally {
    retrying.value = false
  }
}
</script>

<template>
  <div class="qsl-max-w-5xl qsl-space-y-4">
    <RequestState
      :loading="content.loading.value"
      :failure="content.failure.value"
      @retry="reload"
    />
    <RequestState :loading="status.loading.value" :failure="status.failure.value" @retry="reload" />
    <RequestState
      :loading="actions.loading.value"
      :failure="actions.failure.value"
      @retry="reload"
    />
    <AuditPendingNotice
      v-if="status.data.value"
      :pending="status.data.value.auditPending"
      :retrying="retrying"
      :can-retry="instance.permissions.p03AuditRecovery && !saving && !loading"
      @retry="retryAudit"
    />
    <div v-if="errors.length" ref="errorsElement" tabindex="-1">
      <VAlert :closable="false" type="error" title="请核对后继续" role="alert">
        <template #description>
          <ul class="qsl-list-disc qsl-pl-4">
            <li v-for="error in errors" :key="error">{{ error }}</li>
          </ul>
        </template>
        <template #actions>
          <VButton :disabled="busy || loading" @click="reload">重新读取并核对</VButton>
        </template>
      </VAlert>
    </div>
    <template v-if="content.data.value">
      <p class="qsl-text-xs qsl-text-gray-500">
        {{ instance.callsign }} · {{ cardId }} · 编辑始终使用
        UTC。保存只更正这张卡的制卡内容，不回写来源记录。
      </p>
      <QsoIncompleteNotice v-if="form" :input="form" />
      <VCard title="固定的来源与归属">
        <VDescription>
          <VDescriptionItem label="卡款" :content="content.data.value.designName" />
          <VDescriptionItem label="批次 ID" :content="content.data.value.batchId" />
          <VDescriptionItem
            v-if="!content.data.value.eyeball"
            label="原始 QSO ID"
            :content="content.data.value.qsoSnapshots.map((qso) => qso.qsoId).join('、')"
          />
          <VDescriptionItem
            v-if="content.data.value.eyeball?.exchangeId"
            label="来源登记 ID"
            :content="content.data.value.eyeball.exchangeId"
          />
        </VDescription>
        <p class="qsl-mt-3 qsl-text-xs qsl-text-gray-500">
          所属实例、来源关联、卡款、批次及图片保持不变。
        </p>
      </VCard>
      <VAlert
        v-if="needsReload"
        :closable="false"
        type="warning"
        title="输入已保留，请先核对实际保存结果"
        :description="
          status.data.value
            ? `当前查到的状态：${cardStageText(status.data.value)}。重新读取后才能继续编辑。`
            : '重新读取实际卡片后才能继续编辑。'
        "
      />
      <VAlert
        v-else-if="!instance.permissions.canContinueCards"
        :closable="false"
        type="info"
        title="当前业务无操作权限"
        description="可以查看卡片内容，不能编辑。"
      />
      <VAlert
        v-else-if="
          status.data.value &&
          actions.data.value &&
          !cardActionAllowed(actions.data.value, 'EDIT', status.data.value.version) &&
          !status.data.value.auditPending
        "
        :closable="false"
        type="info"
        title="当前卡片不可编辑"
        :description="
          actions.data.value?.blocking ||
          `状态：${cardStageText(status.data.value)}${status.data.value.deleted ? '；已软删除' : ''}。当前没有编辑权限。`
        "
      />
      <VCard v-if="content.data.value?.qsoSnapshots.length" title="选择要更正的通联">
        <p class="qsl-mb-3 qsl-text-sm qsl-text-gray-600">
          更正只更新这张卡内对应的独立快照，不回写原始 QSO，也不调整卡片分组。
        </p>
        <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
          <VButton
            v-for="snapshot in content.data.value.qsoSnapshots"
            :key="snapshot.qsoId"
            :type="snapshot.qsoId === selectedQsoId ? 'secondary' : undefined"
            :disabled="busy || loading"
            @click="chooseSnapshot(snapshot.qsoId)"
            >{{ snapshot.stationCallsign }} ↔ {{ snapshot.call || '未知' }} ·
            {{ snapshot.qsoDate }} · {{ snapshot.qsoId }}</VButton
          >
        </div>
      </VCard>
      <form v-if="eyeballForm" class="qsl-space-y-4" novalidate @submit.prevent="save()">
        <FormKit
          v-if="content.data.value.type === 'EYEBALL_OFFLINE'"
          v-model="occasion"
          type="text"
          label="交换场合名称 *"
          :disabled="!canEdit"
          :delay="0"
          help="只更正本卡的场合名称快照，不回写来源记录。"
        />
        <VAlert
          type="info"
          title="对方完整呼号已固定；更正时请先退回并释放此卡，修正来源后重新建卡。直接从来物建立的眼球卡请释放后从来物重新建立。"
        />
        <EyeballFieldsForm :readonly-call="true" v-model="eyeballForm" :disabled="!canEdit" />
        <VButton
          v-if="instance.permissions.canContinueCards"
          type="secondary"
          :loading="saving"
          :disabled="!canEdit || !dirty"
          @click="save()"
          >保存卡片更正</VButton
        >
      </form>
      <form v-else-if="form" class="qsl-space-y-4" novalidate @submit.prevent="save()">
        <VAlert
          type="info"
          title="对方完整呼号已固定；更正时请先退回并释放此卡，修正来源后重新建卡。"
        />
        <QsoFieldsForm
          :readonly-call="true"
          :allow-incomplete="true"
          v-model="form"
          :disabled="!canEdit"
        />
        <VButton
          v-if="instance.permissions.canContinueCards"
          type="secondary"
          :loading="saving"
          :disabled="!canEdit || !dirty"
          @click="save()"
          >保存卡片更正</VButton
        >
      </form>
      <VAlert
        v-else-if="content.data.value && !content.data.value.qsoSnapshots.length && !eyeballForm"
        :closable="false"
        type="info"
        title="这张卡没有可更正的通联快照"
        description="请返回卡片详情查看保存内容。"
      />
    </template>
    <VButton
      :disabled="busy || loading"
      :route="{
        name: 'QslCardDetail',
        params: { cardId },
        query: { callsignId: instance.callsignId, ...cardListQuery(route.query) },
      }"
      >返回卡片详情</VButton
    >
  </div>
</template>
