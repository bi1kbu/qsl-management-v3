<script setup lang="ts">
import { Dialog, VAlert, VButton, VCard } from '@halo-dev/components'
import { computed, onUnmounted, ref } from 'vue'
import {
  selfProfileApi,
  type SelfProfile,
  type SelfCandidate,
  type SelfAddress,
} from '../self-profile-api'
import { requestFailure, writeFailure } from '../request-failure'
import { useUnsavedForm } from '../use-unsaved-form'

const props = defineProps<{ initial: SelfProfile }>()
const profile = ref<SelfProfile>(props.initial)
const busy = ref(false)
const blocked = ref(false)
const forbidden = ref(false)
const error = ref('')
const mode = ref<'email' | 'candidate' | 'address'>()
const entry = ref<string>()
const email = ref('')
const candidate = ref<{ field: 'QTH' | 'GRID'; value: string }>({ field: 'QTH', value: '' })
const emptyAddress = () => ({
  recipient: '',
  country: '',
  address: '',
  postalCode: '',
  phone: '',
  email: '',
  instructions: '',
})
const address = ref(emptyAddress())
const baseline = ref('')
const snapshot = () =>
  JSON.stringify({ email: email.value, candidate: candidate.value, address: address.value })
const dirty = computed(() => !!mode.value && snapshot() !== baseline.value)
const disabled = computed(
  () => busy.value || blocked.value || forbidden.value || profile.value.auditPending,
)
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
async function edit(kind: 'email' | 'candidate' | 'address', item?: SelfCandidate | SelfAddress) {
  if (disabled.value || !(await close())) return
  entry.value = item?.id
  email.value = profile.value.email || ''
  candidate.value =
    kind === 'candidate' && item && 'field' in item
      ? { field: item.field, value: item.value }
      : { field: 'QTH', value: '' }
  address.value =
    kind === 'address' && item && 'address' in item
      ? {
          recipient: item.recipient || '',
          country: item.country || '',
          address: item.address || '',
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
  if (mode.value === 'email')
    await perform(() => selfProfileApi.email(value.claimId, value.version, email.value || null))
  else if (mode.value === 'candidate') {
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
    if (!address.value.recipient.trim() || !address.value.address.trim()) {
      error.value = '请填写收件人和完整通信地址。'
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
        ? '停用默认地址会同时清空默认选择。历史通联、卡片和寄送快照不变。'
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
  { name: 'recipient', label: '收件人 *', type: 'text' },
  { name: 'country', label: '国家／地区', type: 'text' },
  { name: 'address', label: '完整通信地址 *', type: 'textarea' },
  { name: 'postalCode', label: '邮编', type: 'text' },
  { name: 'phone', label: '电话', type: 'text' },
  { name: 'email', label: '邮箱', type: 'email' },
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
      <p class="qsl-text-sm qsl-text-gray-500">
        修改保存后直接生效；已经保存的通联、卡片和寄送快照保持原样。
      </p>
      <VCard
        v-if="mode"
        :title="
          mode === 'email'
            ? '修改联系邮箱'
            : mode === 'candidate'
              ? '维护QTH／网格'
              : '维护完整地址组'
        "
      >
        <form class="qsl-max-w-3xl qsl-space-y-4" @submit.prevent="save">
          <fieldset :disabled="disabled" class="qsl-space-y-4">
            <FormKit
              v-if="mode === 'email'"
              v-model="email"
              type="email"
              label="联系邮箱"
              :delay="0"
            />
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
            <template v-else>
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
        <p class="qsl-break-all qsl-text-sm">邮箱：{{ profile.email || '未填写' }}</p>
        <VButton class="qsl-mt-3" size="sm" :disabled="disabled" @click="edit('email')"
          >修改邮箱</VButton
        >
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
      <VCard title="完整地址组">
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
              <strong>{{ item.recipient || '收件人未填写' }}</strong> ·
              {{ item.country || '国家／地区未填写' }}{{ item.deleted ? ' · 已停用' : ''
              }}{{ profile.defaultAddressId === item.id ? ' · 默认地址' : '' }}
            </p>
            <p class="qsl-whitespace-pre-wrap qsl-break-words qsl-text-sm">
              {{ item.address || '地址未填写' }}
            </p>
            <p class="qsl-break-words qsl-text-xs qsl-text-gray-500">
              邮编：{{ item.postalCode || '未填写' }} · 电话：{{ item.phone || '未填写' }} ·
              邮箱：{{ item.email || '未填写' }}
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
                v-if="!item.deleted"
                size="sm"
                :disabled="disabled || !!mode"
                @click="
                  perform(() =>
                    selfProfileApi.defaultAddress(
                      profile.claimId,
                      profile.version,
                      profile.defaultAddressId === item.id ? null : item.id,
                    ),
                  )
                "
                >{{ profile.defaultAddressId === item.id ? '取消默认' : '设为默认' }}</VButton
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
