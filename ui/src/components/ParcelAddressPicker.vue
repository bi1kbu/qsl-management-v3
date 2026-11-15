<script setup lang="ts">
import { Dialog, VAlert, VButton, VEmpty } from '@halo-dev/components'
import { computed, onScopeDispose, ref, watch } from 'vue'
import type { PostalContact } from '../parcel-api'
import { referenceApi, type ProfileAddress, type SharedProfile } from '../reference-api'
import { requestFailure, type RequestFailure } from '../request-failure'
import { displayInstant, displayTimeText } from '../time-display'
import { useScopedRequest } from '../use-scoped-request'
import { useTimeDisplay } from '../use-time-display'
import RequestState from './RequestState.vue'

const props = defineProps<{ cardId: string; recipientCallsign: string; disabled: boolean }>()
const emit = defineEmits<{ busy: [value: boolean]; 'access-denied': [failure: RequestFailure] }>()
const contact = defineModel<PostalContact>({ required: true })
const profile = useScopedRequest<SharedProfile | null>()
const checking = ref(false)
const error = ref('')
const applied = ref('')
const subject = computed(() => props.recipientCallsign.trim().toUpperCase())
const addresses = computed(
  () => profile.data.value?.addresses.filter((address) => !address.deleted) || [],
)
const { timeZone } = useTimeDisplay()
let revision = 0
watch(checking, (value) => emit('busy', value))
watch(
  [() => props.cardId, () => props.recipientCallsign],
  () => {
    revision++
    profile.clear()
    checking.value = false
    error.value = ''
    applied.value = ''
  },
  { flush: 'sync' },
)
watch(profile.failure, (failure) => {
  if (failure?.forbidden) emit('access-denied', failure)
})
onScopeDispose(() => {
  revision++
  emit('busy', false)
})

async function load() {
  if (props.disabled || checking.value || !subject.value) return
  error.value = ''
  applied.value = ''
  const targetSubject = subject.value
  await profile.run(async () => {
    try {
      const found = await referenceApi.lookupProfile(targetSubject)
      if (found.subject !== targetSubject)
        throw new Error('档案主体与当前接收主呼号不一致，请重新核对。')
      return found
    } catch (cause) {
      if (requestFailure(cause).status === 404) return null
      throw cause
    }
  })
}

function postal(address: ProfileAddress): PostalContact {
  return {
    recipient: address.recipient ?? '',
    address: address.address ?? '',
    country: address.country,
    postalCode: address.postalCode,
    phone: address.phone,
    email: address.email,
  }
}
const labels: Record<keyof PostalContact, string> = {
  recipient: '收件人',
  address: '地址',
  country: '国家/地区',
  postalCode: '邮编',
  phone: '电话',
  email: '邮箱',
}
function descriptionOfChanges(next: PostalContact) {
  return (Object.keys(labels) as (keyof PostalContact)[])
    .filter((field) => Boolean(contact.value[field]) && contact.value[field] !== next[field])
    .map((field) => `${labels[field]}：${contact.value[field]} → ${next[field] || '留空'}`)
}
function confirm(description: string) {
  return new Promise<boolean>((resolve) =>
    Dialog.warning({
      title: '核对并替换本次收件资料？',
      description,
      confirmText: '使用此完整地址组',
      cancelText: '保留当前填写',
      showCancel: true,
      onConfirm: () => resolve(true),
      onCancel: () => resolve(false),
    }),
  )
}
async function choose(displayed: ProfileAddress) {
  const currentProfile = profile.data.value
  if (props.disabled || checking.value || !currentProfile || currentProfile.deleted) return
  const current = revision
  const targetSubject = subject.value
  checking.value = true
  error.value = ''
  applied.value = ''
  try {
    const latest = await referenceApi.profile(currentProfile.id)
    if (current !== revision) return
    profile.data.value = latest
    if (latest.deleted || latest.subject !== targetSubject) {
      error.value = '该档案已软删除或主体不符，未更改当前收件资料。'
      return
    }
    const address = latest.addresses.find((value) => value.id === displayed.id && !value.deleted)
    if (!address) {
      error.value = '该地址组已删除或不可用，未更改当前收件资料，请重新核对。'
      return
    }
    const next = postal(address)
    const replacements = descriptionOfChanges(next)
    const changed =
      JSON.stringify([
        postal(displayed),
        displayed.instructions,
        displayed.source,
        displayed.verifiedAt,
      ]) !== JSON.stringify([next, address.instructions, address.source, address.verifiedAt])
    if (replacements.length || changed) {
      const details = replacements.length ? `将替换已有内容：${replacements.join('；')}。` : ''
      const updated = changed
        ? `此地址组刚有更新，请核对最新资料。收件人：${address.recipient || '未记录'}；地址：${address.address || '未记录'}；国家/地区：${address.country || '未填写'}；邮编：${address.postalCode || '未填写'}；电话：${address.phone || '未填写'}；邮箱：${address.email || '未填写'}；说明：${address.instructions || '未填写'}；来源：${address.source || '未填写'}；核实时间：${address.verifiedAt ? displayTimeText(displayInstant(address.verifiedAt, timeZone.value)) : '未核实'}。`
        : ''
      if (
        !(await confirm(
          `${updated}${details}本次按整组带入六项收件字段，仍须核对实际寄送资料；共享说明、来源和核实时间只供核对。`,
        ))
      )
        return
    }
    if (current !== revision) return
    contact.value = next
    applied.value = `已选择 ${latest.subject} 的地址组（${address.recipient || '未记录收件人'}），请核对本次实际寄送资料。`
  } catch (cause) {
    if (current !== revision) return
    const failure = requestFailure(cause)
    error.value = failure.message
    if (failure.forbidden) {
      profile.clear()
      emit('access-denied', failure)
    }
  } finally {
    if (current === revision) checking.value = false
  }
}
</script>

<template>
  <div class="qsl-my-4 qsl-space-y-3 qsl-rounded qsl-border qsl-border-gray-100 qsl-p-4">
    <div class="qsl-flex qsl-flex-wrap qsl-items-center qsl-justify-between qsl-gap-3">
      <strong class="qsl-text-sm qsl-font-medium">从共享档案选择完整地址组</strong
      ><VButton
        size="sm"
        :loading="profile.loading.value"
        :disabled="disabled || checking || profile.loading.value || !subject"
        @click="load"
        >查询此主呼号的共享地址</VButton
      >
    </div>
    <p class="qsl-text-xs qsl-text-gray-500">
      仅查询当前最终接收主呼号的准确主体档案；默认地址只作标记，仍须主动选择。手填资料和卡面单个ADDRESS候选不会创建共享地址组。
    </p>
    <RequestState
      :loading="profile.loading.value || checking"
      :failure="profile.failure.value"
      @retry="load"
    />
    <VAlert
      v-if="error"
      :closable="false"
      type="error"
      title="地址未应用，请核对"
      :description="error"
    />
    <p v-if="applied" class="qsl-text-sm qsl-text-gray-600" role="status">{{ applied }}</p>
    <VEmpty
      v-if="profile.data.value === null"
      title="没有此主体的共享档案"
      message="可继续人工填写本次收件资料，或先到公共资料维护完整地址组。"
    />
    <VAlert
      v-else-if="profile.data.value?.deleted"
      :closable="false"
      type="warning"
      title="共享档案已软删除"
      description="不能从此档案选择地址；当前手填收件资料保留。"
    />
    <template v-else-if="profile.data.value">
      <VEmpty
        v-if="!addresses.length"
        title="此档案没有可用完整地址组"
        message="可人工填写，或先到公共资料维护完整地址组。"
      />
      <ul v-else class="qsl-divide-y qsl-divide-gray-100">
        <li v-for="address in addresses" :key="address.id" class="qsl-space-y-2 qsl-py-3">
          <p class="qsl-break-words qsl-text-sm">
            <strong>{{ address.recipient || '未记录收件人' }}</strong
            >{{
              address.id === profile.data.value.defaultAddressId ? ' · 默认地址（仍须选择）' : ''
            }}
          </p>
          <p class="qsl-whitespace-pre-wrap qsl-break-words qsl-text-sm">
            {{ address.address || '未记录地址' }}
          </p>
          <dl class="qsl-grid qsl-gap-2 qsl-text-xs qsl-text-gray-500 sm:qsl-grid-cols-2">
            <div>国家/地区：{{ address.country || '未填写' }}</div>
            <div>邮编：{{ address.postalCode || '未填写' }}</div>
            <div>电话：{{ address.phone || '未填写' }}</div>
            <div>邮箱：{{ address.email || '未填写' }}</div>
            <div class="qsl-break-words">说明：{{ address.instructions || '未填写' }}</div>
            <div class="qsl-break-words">来源：{{ address.source || '未填写' }}</div>
            <div>
              核实时间：{{
                address.verifiedAt
                  ? displayTimeText(displayInstant(address.verifiedAt, timeZone))
                  : '未核实'
              }}
            </div>
          </dl>
          <VButton size="sm" :disabled="disabled || checking" @click="choose(address)"
            >选择并核对此地址组</VButton
          >
        </li>
      </ul>
    </template>
  </div>
</template>
