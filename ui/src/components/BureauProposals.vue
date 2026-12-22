<script setup lang="ts">
import PostalAddressFields from './PostalAddressFields.vue'
import { postalAddressText } from '../postal-address'
import { Dialog, VAlert, VButton, VCard, VEmpty, VModal } from '@halo-dev/components'
import { computed, onUnmounted, ref, watch } from 'vue'
import {
  bureauProposalApi,
  type BureauProposal,
  type BureauProposalDetails,
} from '../bureau-proposal-api'
import { bureauApi } from '../bureau-api'
import { requestFailure, writeFailure } from '../request-failure'
import { displayInstant, displayTimeText } from '../time-display'
import { useTimeDisplay } from '../use-time-display'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'
import ListCardHeader from './ListCardHeader.vue'
import ListFilterBar from './ListFilterBar.vue'
import ListFilterToggle from './ListFilterToggle.vue'
import ListPagination from './ListPagination.vue'
import RequestState from './RequestState.vue'
import HeaderSearchField from './HeaderSearchField.vue'

const records = useScopedRequest<Awaited<ReturnType<typeof bureauProposalApi.list>>>()
const page = ref(1)
const includeReviewed = ref(false)
const load = () => records.run(() => bureauProposalApi.list(page.value, includeReviewed.value))
watch([page, includeReviewed], load, { immediate: true })
const selected = ref<BureauProposal>()
const form = ref<BureauProposalDetails>()
const opened = ref(false)
const busy = ref(false)
const error = ref('')
const reason = ref('')
const originalForm = ref('')
const snapshot = () => JSON.stringify({ details: form.value, reason: reason.value })
const dirty = computed(() => opened.value && snapshot() !== originalForm.value)
useUnsavedForm(dirty, busy)
let active = true
let selection = 0
onUnmounted(() => {
  active = false
  selection++
})
const { timeZone } = useTimeDisplay()
const states = {
  PENDING: '待审批',
  APPROVING_NEW: '审批未完成',
  APPROVED: '已通过',
  REJECTED: '已拒绝',
}
const editable = computed(
  () => selected.value?.status.state === 'PENDING' && !selected.value.status.auditPending,
)
const query = ref('')
const existing = useScopedRequest<Awaited<ReturnType<typeof bureauApi.list>>>()
const existingPage = ref(1)
const applied = ref('')
const loadExisting = () =>
  existing.run(() =>
    bureauApi.list({
      query: applied.value,
      enabled: true,
      deleted: false,
      page: existingPage.value,
      size: 10,
    }),
  )
const fields: {
  name: keyof BureauProposalDetails
  label: string
  limit: number
  required?: boolean
  type?: string
}[] = [
  { name: 'name', label: '卡片局名称', limit: 200, required: true },
  { name: 'recipient', label: '收件名称', limit: 200, required: true },
  { name: 'postalCode', label: '邮编', limit: 40 },
  { name: 'phone', label: '电话', limit: 100 },
  { name: 'email', label: '邮箱', limit: 320 },
  { name: 'instructions', label: '接收说明', limit: 2000, type: 'textarea' },
]
function useProposal(item: BureauProposal) {
  selected.value = item
  form.value = { ...(item.approvedDetails || item.details) }
  reason.value = ''
  originalForm.value = snapshot()
}
function open(item: BureauProposal) {
  if (busy.value || opened.value) return
  selection++
  useProposal(item)
  error.value = ''
  existing.clear()
  query.value = ''
  applied.value = ''
  existingPage.value = 1
  opened.value = true
}
async function confirmDiscard(): Promise<boolean> {
  if (busy.value) return false
  if (!dirty.value) return true
  const current = selection
  return new Promise((resolve) =>
    Dialog.warning({
      title: '放弃尚未提交的修改？',
      description: '尚未提交的卡片局资料和拒绝原因将被丢弃，已保存的审批结果不受影响。',
      confirmText: '放弃修改',
      cancelText: '继续填写',
      showCancel: true,
      onConfirm: () => resolve(active && current === selection && !busy.value),
      onCancel: () => resolve(false),
    }),
  )
}
async function close() {
  if (!(await confirmDiscard())) return false
  selection++
  opened.value = false
  selected.value = undefined
  form.value = undefined
  existing.clear()
  return true
}
defineExpose({ close })

async function act(value: BureauProposal, action: () => Promise<BureauProposal>) {
  if (!active || !opened.value || selected.value !== value || busy.value) return
  const current = selection
  busy.value = true
  error.value = ''
  try {
    const result = await action()
    if (!active || current !== selection) return
    useProposal(result)
    await load()
  } catch (cause) {
    if (active && current === selection) error.value = writeFailure(cause).message
  } finally {
    if (active && current === selection) busy.value = false
  }
}
async function reloadSelected() {
  const value = selected.value
  if (!value || !(await confirmDiscard()) || selected.value !== value) return
  const current = selection
  busy.value = true
  error.value = ''
  try {
    const result = await bureauProposalApi.get(value.status.id)
    if (active && current === selection) useProposal(result)
  } catch (cause) {
    if (active && current === selection) error.value = requestFailure(cause).message
  } finally {
    if (active && current === selection) busy.value = false
  }
}
function approveNew() {
  if (!selected.value || !form.value || !editable.value || busy.value) return
  const value = selected.value
  const details = { ...form.value }
  if (
    !details.country.trim() ||
    !details.addressLine2.trim() ||
    fields.some((field) => field.required && !details[field.name]?.trim())
  ) {
    error.value = '请填齐名称、国家／地区、收件名称和详细地址。'
    return
  }
  Dialog.warning({
    title: '核实后加入正式卡片局名录？',
    description: '保存的中转资料会供所有呼号选用；原提报资料保留。',
    confirmText: '批准并新建',
    showCancel: true,
    onConfirm: () =>
      act(value, () => bureauProposalApi.approveNew(value.status.id, value.version, details)),
  })
}
function approveExisting(id: string, name: string) {
  const value = selected.value
  if (!value || !editable.value || busy.value) return
  Dialog.warning({
    title: `归入正式名录中的“${name}”？`,
    description:
      '本次申请将使用这条正式卡片局，不新建重复条目。请核对其收件人和地址；上方输入的核实资料不会修改已有卡片局。',
    confirmText: '确认归入',
    showCancel: true,
    onConfirm: () =>
      act(value, () => bureauProposalApi.approveExisting(value.status.id, value.version, id)),
  })
}
function reject() {
  const value = selected.value
  if (!value || !editable.value || busy.value) return
  if (!reason.value.trim()) {
    error.value = '请填写拒绝原因。'
    return
  }
  const explanation = reason.value
  Dialog.warning({
    title: '拒绝这项卡片局提报？',
    description: '相关换卡申请仍需核对寄送路线，不会自动改为直邮。',
    confirmText: '拒绝提报',
    confirmType: 'danger',
    showCancel: true,
    onConfirm: () =>
      act(value, () => bureauProposalApi.reject(value.status.id, value.version, explanation)),
  })
}
function resume() {
  const value = selected.value
  if (value) void act(value, () => bureauProposalApi.resume(value.status.id))
}
function retryAudit() {
  const value = selected.value
  if (value) void act(value, () => bureauProposalApi.retryAudit(value.status.id))
}
function searchExisting() {
  applied.value = query.value.trim()
  existingPage.value = 1
  void loadExisting()
}
function turnExistingPage(value: number) {
  existingPage.value = value
  void loadExisting()
}
</script>
<template>
  <VCard :body-class="['!qsl-p-0']">
    <template #header><ListCardHeader title="卡片局待审批" /></template>
    <ListFilterBar>
      <span class="qsl-text-xs qsl-text-gray-500">默认显示待审批、审批未完成及审计待补记。</span>
      <ListFilterToggle v-model:active="includeReviewed" @update:active="page = 1"
        >包含已审核</ListFilterToggle
      >
      <VButton :disabled="records.loading.value" @click="load">刷新</VButton>
    </ListFilterBar>
    <RequestState :loading="records.loading.value" :failure="records.failure.value" @retry="load" />
    <template v-if="records.data.value">
      <VEmpty
        v-if="!records.data.value.items.length"
        title="没有卡片局提报"
        message="访客提交的新卡片局会在这里等待核实。"
      />
      <ul v-else class="qsl-divide-y qsl-divide-gray-100">
        <li v-for="item in records.data.value.items" :key="item.status.id" class="qsl-list-row">
          <div class="qsl-min-w-0">
            <strong class="qsl-text-sm">{{ item.details.name }}</strong>
            <p class="qsl-mt-1 qsl-text-xs qsl-text-gray-500">
              {{ item.details.country }} · {{ states[item.status.state]
              }}{{ item.status.auditPending ? ' · 审计待补记' : '' }} ·
              {{ displayTimeText(displayInstant(item.submittedAt, timeZone)) }}
            </p>
            <p class="qsl-mt-1 qsl-break-words qsl-text-xs qsl-text-gray-500">
              {{ postalAddressText(item.details, ' · ') }}
            </p>
          </div>
          <VButton size="sm" @click="open(item)">查看与审核</VButton>
        </li>
      </ul>
      <ListPagination
        :page="page"
        :size="records.data.value.size"
        :total="records.data.value.total"
        :disabled="records.loading.value || busy"
        @change="(value) => (page = value)"
      />
    </template>
  </VCard>
  <VModal
    v-if="opened && selected && form"
    :visible="opened"
    title="核实卡片局提报"
    :width="760"
    :layer-closable="!busy"
    @close="close"
  >
    <div class="qsl-space-y-4">
      <VAlert v-if="error" type="error" :title="error" :closable="false" />
      <p class="qsl-text-sm">{{ states[selected.status.state] }}</p>
      <p class="qsl-text-sm qsl-font-medium">
        {{ selected.approvedDetails ? '批准时保存的资料' : '提报资料（核实后可修改并批准新建）' }}
      </p>
      <fieldset :disabled="busy || !editable" class="qsl-grid qsl-gap-3 sm:qsl-grid-cols-2">
        <FormKit
          v-for="field in fields"
          :key="field.name"
          v-model="form[field.name]"
          :type="field.type || 'text'"
          :label="field.label + (field.required ? ' *' : '')"
          :maxlength="field.limit"
          :delay="0"
        />
        <PostalAddressFields
          v-model:country="form.country"
          v-model:address-line1="form.addressLine1"
          v-model:address-line2="form.addressLine2"
          country-required
        />
      </fieldset>
      <div v-if="selected.approvedDetails" class="qsl-space-y-1 qsl-text-sm">
        <h3 class="qsl-font-medium">原始提报资料</h3>
        <p>国家或地区：{{ selected.details.country }}</p>
        <p class="qsl-whitespace-pre-wrap qsl-break-words">
          中转地址：{{ postalAddressText(selected.details) }}
        </p>
        <p
          v-for="field in fields"
          :key="field.name"
          class="qsl-whitespace-pre-wrap qsl-break-words"
        >
          {{ field.label }}：{{ selected.details[field.name] || '未填写' }}
        </p>
      </div>
      <template v-if="editable">
        <button type="button" class="btn btn-md btn-success" :disabled="busy" @click="approveNew">
          批准并新建正式卡片局
        </button>
        <VCard :body-class="['!qsl-p-0']"
          ><template #header
            ><ListCardHeader title="或归入已有卡片局"
              ><form class="qsl-list-toolbar" @submit.prevent="searchExisting">
                <HeaderSearchField v-model="query" label="搜索正式卡片局" /><VButton
                  :disabled="busy || existing.loading.value"
                  @click="searchExisting"
                  >查询</VButton
                >
              </form></ListCardHeader
            ></template
          >
          <RequestState
            :loading="existing.loading.value"
            :failure="existing.failure.value"
            @retry="loadExisting"
          />
          <template v-if="existing.data.value"
            ><VEmpty
              v-if="!existing.data.value.items.length"
              title="没有匹配的正式卡片局"
              message="可调整搜索，或核实提报后新建。" />
            <ul class="qsl-divide-y">
              <li v-for="bureau in existing.data.value.items" :key="bureau.id" class="qsl-list-row">
                <div>
                  <strong class="qsl-text-sm">{{ bureau.name }}</strong>
                  <p class="qsl-mt-1 qsl-text-xs qsl-text-gray-500">
                    {{ bureau.recipient }} · {{ postalAddressText(bureau, ' · ') }}
                  </p>
                </div>
                <VButton
                  size="sm"
                  :disabled="busy || bureau.auditPending"
                  @click="approveExisting(bureau.id, bureau.name)"
                  >归入此局</VButton
                >
              </li>
            </ul>
            <ListPagination
              :page="existingPage"
              :size="existing.data.value.size"
              :total="existing.data.value.total"
              :disabled="existing.loading.value || busy"
              @change="turnExistingPage"
          /></template>
        </VCard>
        <FormKit
          v-model="reason"
          type="textarea"
          label="拒绝原因"
          :maxlength="2000"
          :disabled="busy"
          :delay="0"
        /><VButton type="danger" :disabled="busy || !reason.trim()" @click="reject"
          >拒绝提报</VButton
        >
      </template>
      <p v-if="selected.decision" class="qsl-text-sm">
        审核人：{{ selected.decision.actor }} ·
        {{ displayTimeText(displayInstant(selected.decision.at, timeZone)) }}
      </p>
      <p v-if="selected.decision?.reason" class="qsl-text-sm qsl-whitespace-pre-wrap">
        {{ selected.decision.reason }}
      </p>
      <button
        v-if="selected.status.state === 'APPROVING_NEW'"
        type="button"
        class="btn btn-md btn-success"
        :disabled="busy"
        @click="resume"
      >
        继续原审批
      </button>
      <VButton v-if="selected.status.auditPending" :disabled="busy" @click="retryAudit"
        >补记审计</VButton
      >
      <VButton
        v-if="selected.status.bureauId"
        :route="{ name: 'QslBureauDetail', params: { bureauId: selected.status.bureauId } }"
        >查看正式卡片局</VButton
      >
    </div>
    <template #footer
      ><VButton :disabled="busy" @click="reloadSelected">重新读取</VButton
      ><VButton :disabled="busy" @click="close">关闭</VButton></template
    >
  </VModal>
</template>
