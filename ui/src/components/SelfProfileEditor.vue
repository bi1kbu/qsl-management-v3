<script setup lang="ts">
import PostalAddressFields from './PostalAddressFields.vue'
import { postalAddressText } from '../postal-address'
import { Dialog, VAlert, VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, onUnmounted, ref, watch } from 'vue'
import {
  receivingMethods,
  selfProfileApi,
  type ReceivingMethod,
  type ReceivingBureau,
  type SelfPage,
  type SelfProfile,
  type SelfCandidate,
  type SelfAddress,
} from '../self-profile-api'
import { requestFailure, writeFailure } from '../request-failure'
import { useUnsavedForm } from '../use-unsaved-form'
import { useScopedRequest } from '../use-scoped-request'
import ListPagination from './ListPagination.vue'
import RequestState from './RequestState.vue'

const props = defineProps<{ initial: SelfProfile }>()
const profile = ref<SelfProfile>(props.initial)
const busy = ref(false)
const blocked = ref(false)
const forbidden = ref(false)
const error = ref('')
const mode = ref<'contact' | 'candidate' | 'address' | 'receiving'>()
const entry = ref<string>()
const email = ref('')
const phone = ref('')
const receivingMethod = ref<ReceivingMethod | ''>('')
const receivingAddressId = ref('')
const bureauId = ref('')
const bureauName = ref('')
const bureauQuery = ref('')
const appliedBureauQuery = ref('')
const bureauPage = ref(1)
const bureaus = useScopedRequest<SelfPage<ReceivingBureau>>()
const loadBureaus = () =>
  bureaus.run(() =>
    selfProfileApi.bureaus(profile.value.claimId, appliedBureauQuery.value, bureauPage.value),
  )
const bureauPickerOpen = computed(
  () => mode.value === 'receiving' && receivingMethod.value === 'BURO',
)
watch(bureauPickerOpen, (open) => {
  if (open) void loadBureaus()
  else bureaus.clear()
})
watch(bureaus.failure, (failure) => {
  if (failure?.forbidden) {
    forbidden.value = true
    error.value = failure.message
  }
})
function searchBureaus(page: number) {
  if (disabled.value || !bureauPickerOpen.value) return
  if (page === 1) appliedBureauQuery.value = bureauQuery.value.trim()
  bureauPage.value = page
  void loadBureaus()
}
function selectBureau(bureau: ReceivingBureau) {
  bureauId.value = bureau.id
  bureauName.value = bureau.name
}
const candidate = ref<{ field: 'QTH' | 'GRID'; value: string }>({ field: 'QTH', value: '' })
const emptyAddress = () => ({
  recipient: '',
  country: '',
  addressLine1: '',
  addressLine2: '',
  postalCode: '',
  phone: '',
  email: '',
  instructions: '',
})
const address = ref(emptyAddress())
const baseline = ref('')
const snapshot = () =>
  JSON.stringify({
    email: email.value,
    phone: phone.value,
    candidate: candidate.value,
    address: address.value,
    method: receivingMethod.value,
    addressId: receivingAddressId.value,
    bureauId: bureauId.value,
  })
const dirty = computed(() => !!mode.value && snapshot() !== baseline.value)
const disabled = computed(
  () => busy.value || blocked.value || forbidden.value || profile.value.auditPending,
)
const activeAddresses = computed(() => profile.value.addresses.filter((item) => !item.deleted))
const completeAddresses = computed(() =>
  activeAddresses.value.filter((item) => item.recipient?.trim() && item.addressLine2?.trim()),
)
const directAddress = computed(() =>
  activeAddresses.value.find((item) => item.id === profile.value.defaultAddressId),
)
const needsAddress = computed(
  () =>
    profile.value.receivingMethod === 'DIRECT' &&
    !completeAddresses.value.some((item) => item.id === profile.value.defaultAddressId),
)
const needsContact = computed(() => !profile.value.phone?.trim() || !profile.value.email?.trim())
useUnsavedForm(dirty, busy)
let active = true
onUnmounted(() => {
  active = false
})
async function close() {
  if (busy.value) return false
  if (!dirty.value && !blocked.value) return true
  return new Promise<boolean>((resolve) =>
    Dialog.warning({
      title: '离开当前资料？',
      description: '尚未保存的输入将被丢弃；保存结果待核对时，请重新读取确认实际资料。',
      confirmText: '离开',
      cancelText: '继续核对',
      showCancel: true,
      onConfirm: () => resolve(active && !busy.value),
      onCancel: () => resolve(false),
    }),
  )
}
defineExpose({ close })
async function edit(kind: NonNullable<typeof mode.value>, item?: SelfCandidate | SelfAddress) {
  if (disabled.value || !(await close())) return
  entry.value = item?.id
  email.value = profile.value.email || ''
  phone.value = profile.value.phone || ''
  if (kind === 'receiving') {
    receivingMethod.value = profile.value.receivingMethod || ''
    receivingAddressId.value =
      completeAddresses.value.find((item) => item.id === profile.value.defaultAddressId)?.id || ''
    bureauId.value = profile.value.receivingBureauName ? profile.value.receivingBureauId || '' : ''
    bureauName.value = profile.value.receivingBureauName || ''
    bureauQuery.value = ''
    appliedBureauQuery.value = ''
    bureauPage.value = 1
  }
  candidate.value =
    kind === 'candidate' && item && 'field' in item
      ? { field: item.field, value: item.value }
      : { field: 'QTH', value: '' }
  address.value =
    kind === 'address' && item && 'addressLine2' in item
      ? {
          recipient: item.recipient || '',
          country: item.country || '',
          addressLine1: item.addressLine1 || '',
          addressLine2: item.addressLine2 || '',
          postalCode: item.postalCode || '',
          phone: item.phone || '',
          email: item.email || '',
          instructions: item.instructions || '',
        }
      : emptyAddress()
  mode.value = kind
  baseline.value = snapshot()
  error.value = ''
}
async function perform(action: () => Promise<SelfProfile>) {
  if (busy.value || forbidden.value) return
  busy.value = true
  error.value = ''
  try {
    const result = await action()
    if (!active) return
    profile.value = result
    mode.value = undefined
    blocked.value = false
  } catch (cause) {
    if (!active) return
    const failure = writeFailure(cause)
    error.value = failure.message
    forbidden.value = failure.forbidden
    blocked.value =
      failure.forbidden ||
      failure.status === 409 ||
      failure.status === undefined ||
      failure.status >= 500
  } finally {
    if (active) busy.value = false
  }
}
async function save() {
  if (disabled.value) return
  const value = profile.value
  if (mode.value === 'contact')
    await perform(() =>
      selfProfileApi.contact(
        value.claimId,
        value.version,
        phone.value || null,
        email.value || null,
      ),
    )
  else if (mode.value === 'receiving') {
    const method = receivingMethod.value
    if (!method) {
      error.value = '请选择接收方式。'
      return
    }
    if (method === 'BURO' && !bureauId.value) {
      error.value = '请选择卡片局。'
      return
    }
    const directInput = method === 'DIRECT' && !receivingAddressId.value
    if (directInput && (!address.value.recipient.trim() || !address.value.addressLine2.trim())) {
      error.value = '请填写收件人和街道、门牌号等详细地址。'
      return
    }
    await perform(() =>
      selfProfileApi.receiving(value.claimId, value.version, {
        method,
        ...(method === 'BURO' ? { bureauId: bureauId.value } : {}),
        ...(method === 'DIRECT'
          ? directInput
            ? { address: { ...address.value } }
            : { addressId: receivingAddressId.value }
          : {}),
      }),
    )
  } else if (mode.value === 'candidate') {
    if (!candidate.value.value.trim()) {
      error.value = '请填写QTH或网格。'
      return
    }
    await perform(() =>
      selfProfileApi.candidate(
        value.claimId,
        entry.value,
        value.version,
        candidate.value.field,
        candidate.value.value,
      ),
    )
  } else if (mode.value === 'address') {
    if (!address.value.recipient.trim() || !address.value.addressLine2.trim()) {
      error.value = '请填写收件人和街道、门牌号等详细地址。'
      return
    }
    await perform(() =>
      selfProfileApi.address(value.claimId, entry.value, value.version, { ...address.value }),
    )
  }
}
async function reload() {
  if (!(await close())) return
  busy.value = true
  try {
    const result = await selfProfileApi.profile(profile.value.claimId)
    if (!active) return
    profile.value = result
    mode.value = undefined
    blocked.value = false
    forbidden.value = false
    error.value = ''
  } catch (cause) {
    if (active) {
      const failure = requestFailure(cause)
      error.value = failure.message
      forbidden.value = failure.forbidden
    }
  } finally {
    if (active) busy.value = false
  }
}
function state(kind: 'candidate' | 'address', item: SelfCandidate | SelfAddress) {
  if (disabled.value || mode.value) return
  const value = profile.value
  Dialog.warning({
    title: item.deleted ? '恢复这项资料？' : '停用这项资料？',
    description:
      kind === 'address'
        ? '停用后将没有默认地址，直到你重新指定。以前的通联、卡片和寄送资料仍保留原内容。'
        : '停用后退出正常候选，原记录和历史资料仍保留。',
    confirmText: item.deleted ? '恢复' : '停用',
    confirmType: item.deleted ? 'primary' : 'danger',
    showCancel: true,
    onConfirm: () => {
      if (!disabled.value && profile.value === value)
        void perform(() =>
          kind === 'candidate'
            ? selfProfileApi.candidateState(value.claimId, item.id, value.version, !item.deleted)
            : selfProfileApi.addressState(value.claimId, item.id, value.version, !item.deleted),
        )
    },
  })
}
const addressFields = [
  { name: 'postalCode', label: '邮编', type: 'text' },
  { name: 'phone', label: '电话', type: 'tel' },
  { name: 'email', label: '电子邮箱', type: 'email' },
  { name: 'instructions', label: '寄送说明', type: 'textarea' },
] as const
</script>
<template>
  <div class="qsl-space-y-4">
    <VAlert v-if="error" :closable="false" type="error" title="操作未完成" :description="error" />
    <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
      <VButton :disabled="busy" @click="reload">重新读取资料</VButton>
      <VButton
        v-if="profile.auditPending && !forbidden"
        :disabled="busy"
        @click="perform(() => selfProfileApi.retryProfile(profile.claimId))"
        >补记资料审计</VButton
      >
    </div>
    <template v-if="!forbidden">
      <VCard title="接收方式">
        <template #actions>
          <VButton
            size="sm"
            type="secondary"
            :disabled="disabled || mode === 'receiving'"
            @click="edit('receiving')"
          >
            {{ profile.receivingMethod ? '调整接收方式' : '选择接收方式' }}
          </VButton>
        </template>
        <div class="qsl-space-y-3">
          <p class="qsl-text-sm">
            {{
              profile.receivingMethod
                ? receivingMethods[profile.receivingMethod]
                : '请选择你希望接收卡片的方式。'
            }}
          </p>
          <p v-if="profile.receivingMethod === 'BURO'" class="qsl-text-sm">
            {{ profile.receivingBureauName || '原卡片局当前不可用，请重新选择。' }}
          </p>
          <div
            v-if="needsAddress && mode !== 'receiving' && mode !== 'address'"
            class="qsl-space-y-2"
          >
            <VAlert
              :closable="false"
              type="warning"
              title="请完善收件地址"
              description="请填写收件人和街道、门牌号等详细地址。"
            />
            <VButton
              size="sm"
              :disabled="disabled"
              @click="directAddress ? edit('address', directAddress) : edit('receiving')"
              >完善收件地址</VButton
            >
          </div>
        </div>
      </VCard>
      <VCard
        v-if="mode"
        :title="
          mode === 'contact'
            ? '修改联系资料'
            : mode === 'candidate'
              ? '维护QTH／网格'
              : mode === 'receiving'
                ? '选择接收方式'
                : '维护完整地址组'
        "
      >
        <form class="qsl-max-w-3xl qsl-space-y-4" @submit.prevent="save">
          <fieldset :disabled="disabled" class="qsl-space-y-4">
            <template v-if="mode === 'contact'">
              <FormKit v-model="phone" type="tel" label="电话" :delay="0" />
              <FormKit v-model="email" type="email" label="联系邮箱" :delay="0" />
            </template>
            <template v-else-if="mode === 'candidate'">
              <FormKit
                v-model="candidate.field"
                type="select"
                label="资料类型"
                :disabled="!!entry"
                :options="[
                  { value: 'QTH', label: 'QTH' },
                  { value: 'GRID', label: '网格' },
                ]"
                :delay="0"
              />
              <FormKit v-model="candidate.value" type="text" label="内容 *" :delay="0" />
            </template>
            <template v-else-if="mode === 'receiving'">
              <FormKit
                v-model="receivingMethod"
                type="radio"
                label="接收方式"
                :options="receivingMethods"
                :delay="0"
              />
              <FormKit
                v-if="receivingMethod === 'DIRECT' && completeAddresses.length"
                v-model="receivingAddressId"
                type="select"
                label="直邮地址"
                :options="[
                  { value: '', label: '填写新地址' },
                  ...completeAddresses.map((item) => ({
                    value: item.id,
                    label: `${item.recipient} · ${postalAddressText(item, ' · ')}`,
                  })),
                ]"
                :delay="0"
              />
              <div v-if="receivingMethod === 'BURO'" class="qsl-space-y-2">
                <p v-if="bureauName" class="qsl-text-sm">已选卡片局：{{ bureauName }}</p>
                <FormKit
                  v-model="bureauQuery"
                  type="search"
                  label="按名称或国家／地区搜索卡片局"
                  :delay="0"
                  @keydown.enter.prevent="searchBureaus(1)"
                />
                <VButton @click="searchBureaus(1)">搜索卡片局</VButton>
                <RequestState
                  :loading="bureaus.loading.value"
                  :failure="bureaus.failure.value"
                  @retry="loadBureaus"
                />
                <template v-if="bureaus.data.value">
                  <VEmpty v-if="!bureaus.data.value.items.length" title="没有找到可选的卡片局" />
                  <ul class="qsl-divide-y qsl-divide-gray-100">
                    <li
                      v-for="bureau in bureaus.data.value.items"
                      :key="bureau.id"
                      class="qsl-list-row"
                    >
                      <span class="qsl-text-sm"
                        >{{ bureau.name }}{{ bureau.country ? ` · ${bureau.country}` : '' }}</span
                      >
                      <VButton
                        size="sm"
                        :disabled="disabled || bureauId === bureau.id"
                        @click="selectBureau(bureau)"
                      >
                        {{ bureauId === bureau.id ? '已选择' : '选择' }}
                      </VButton>
                    </li>
                  </ul>
                  <ListPagination
                    :page="bureauPage"
                    :size="bureaus.data.value.size"
                    :total="bureaus.data.value.total"
                    :disabled="disabled"
                    @change="searchBureaus"
                  />
                </template>
              </div>
            </template>
            <template
              v-if="
                mode === 'address' ||
                (mode === 'receiving' && receivingMethod === 'DIRECT' && !receivingAddressId)
              "
            >
              <FormKit v-model="address.recipient" type="text" label="收件人 *" :delay="0" />
              <PostalAddressFields
                v-model:country="address.country"
                v-model:address-line1="address.addressLine1"
                v-model:address-line2="address.addressLine2"
              />
              <FormKit
                v-for="field in addressFields"
                :key="field.name"
                v-model="address[field.name]"
                :type="field.type"
                :label="field.label"
                :delay="0"
              />
            </template>
          </fieldset>
          <div class="qsl-flex qsl-gap-2">
            <VButton type="secondary" :disabled="disabled" :loading="busy" @click="save"
              >保存修改</VButton
            >
            <VButton
              :disabled="busy"
              @click="
                async () => {
                  if (await close()) mode = undefined
                }
              "
              >关闭编辑</VButton
            >
          </div>
        </form>
      </VCard>
      <VCard title="联系资料">
        <template #actions
          ><VButton size="sm" :disabled="disabled" @click="edit('contact')"
            >修改联系资料</VButton
          ></template
        >
        <div class="qsl-space-y-2">
          <VAlert
            v-if="needsContact && mode !== 'contact'"
            :closable="false"
            type="warning"
            title="请完善联系资料"
            description="请填写电话和联系邮箱。"
          />
          <p class="qsl-break-all qsl-text-sm">电话：{{ profile.phone || '未填写' }}</p>
          <p class="qsl-break-all qsl-text-sm">联系邮箱：{{ profile.email || '未填写' }}</p>
        </div>
      </VCard>
      <VCard title="QTH与网格">
        <template #actions
          ><VButton size="sm" :disabled="disabled" @click="edit('candidate')"
            >新增候选</VButton
          ></template
        >
        <p v-if="!profile.candidates.length" class="qsl-text-sm qsl-text-gray-500">
          尚无QTH或网格候选。
        </p>
        <ul class="qsl-divide-y qsl-divide-gray-100">
          <li v-for="item in profile.candidates" :key="item.id" class="qsl-list-row">
            <span class="qsl-break-all qsl-text-sm"
              >{{ item.field === 'GRID' ? '网格' : 'QTH' }}：{{ item.value
              }}{{ item.deleted ? ' · 已停用' : '' }}</span
            >
            <div class="qsl-flex qsl-gap-2">
              <VButton
                v-if="!item.deleted"
                size="sm"
                :disabled="disabled"
                @click="edit('candidate', item)"
                >修改</VButton
              >
              <VButton
                size="sm"
                :type="item.deleted ? 'default' : 'danger'"
                :disabled="disabled || !!mode"
                @click="state('candidate', item)"
                >{{ item.deleted ? '恢复' : '停用' }}</VButton
              >
            </div>
          </li>
        </ul>
      </VCard>
      <VCard
        v-if="
          profile.receivingMethod === 'DIRECT' &&
          (mode !== 'receiving' || receivingMethod === 'DIRECT')
        "
        title="直邮地址"
      >
        <template #actions
          ><VButton size="sm" :disabled="disabled" @click="edit('address')"
            >新增地址组</VButton
          ></template
        >
        <p v-if="!profile.addresses.length" class="qsl-text-sm qsl-text-gray-500">
          尚无完整地址组。
        </p>
        <ul class="qsl-divide-y qsl-divide-gray-100">
          <li v-for="item in profile.addresses" :key="item.id" class="qsl-py-3 qsl-space-y-2">
            <p class="qsl-break-words qsl-text-sm">
              <strong>{{ item.recipient || '收件人未填写' }}</strong>
              {{ item.country ? ` · ${item.country}` : '' }}{{ item.deleted ? ' · 已停用' : ''
              }}{{ profile.defaultAddressId === item.id ? ' · 当前地址' : '' }}
            </p>
            <p class="qsl-whitespace-pre-wrap qsl-break-words qsl-text-sm">
              {{ postalAddressText(item) || '地址未填写' }}
            </p>
            <p class="qsl-break-words qsl-text-xs qsl-text-gray-500">
              邮编：{{ item.postalCode || '未填写' }} · 电话：{{ item.phone || '未填写' }} ·
              电子邮箱：{{ item.email || '未填写' }}
            </p>
            <p v-if="item.instructions" class="qsl-whitespace-pre-wrap qsl-break-words qsl-text-sm">
              寄送说明：{{ item.instructions }}
            </p>
            <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
              <VButton
                v-if="!item.deleted"
                size="sm"
                :disabled="disabled"
                @click="edit('address', item)"
                >修改</VButton
              >
              <VButton
                v-if="
                  completeAddresses.some((address) => address.id === item.id) &&
                  profile.defaultAddressId !== item.id
                "
                size="sm"
                :disabled="disabled || !!mode"
                @click="
                  perform(() =>
                    selfProfileApi.receiving(profile.claimId, profile.version, {
                      method: 'DIRECT',
                      addressId: item.id,
                    }),
                  )
                "
                >用作当前地址</VButton
              >
              <VButton
                size="sm"
                :type="item.deleted ? 'default' : 'danger'"
                :disabled="disabled || !!mode"
                @click="state('address', item)"
                >{{ item.deleted ? '恢复' : '停用' }}</VButton
              >
            </div>
          </li>
        </ul>
      </VCard>
    </template>
  </div>
</template>
