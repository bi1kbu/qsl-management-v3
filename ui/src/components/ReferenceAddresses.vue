<script setup lang="ts">
import PostalAddressFields from './PostalAddressFields.vue'
import { postalAddressText } from '../postal-address'
import { Dialog, VAlert, VButton, VCard, VEmpty } from '@halo-dev/components'
import ListFilterToggle from './ListFilterToggle.vue'
import { computed, ref } from 'vue'
import {
  referenceApi,
  type AddressInput,
  type ProfileAddress,
  type SharedProfile,
} from '../reference-api'
import { displayInstant, displayTimeText } from '../time-display'
import { useTimeDisplay } from '../use-time-display'
import { useUnsavedForm } from '../use-unsaved-form'
import { verifiedAtUtc } from '../reference-form'
import UtcDateTimePicker from './UtcDateTimePicker.vue'

const props = defineProps<{
  profile: SharedProfile
  busy: boolean
  perform: (action: () => Promise<SharedProfile>) => Promise<boolean>
}>()
function empty() {
  return {
    recipient: '',
    country: '',
    addressLine1: '',
    addressLine2: '',
    postalCode: '',
    phone: '',
    email: '',
    instructions: '',
    source: '',
    verifiedAt: '',
  }
}
const form = ref(empty())
const timeError = ref('')
const baseline = ref(JSON.stringify(form.value))
const editing = ref<string>()
const open = ref(false)
const showDeleted = ref(false)
const dirty = computed(() => open.value && JSON.stringify(form.value) !== baseline.value)
const busy = computed(() => props.busy)
const disabled = computed(() => props.busy || props.profile.deleted || props.profile.auditPending)
const visible = computed(() =>
  props.profile.addresses.filter((item) => item.deleted === showDeleted.value),
)
const { timeZone } = useTimeDisplay()
useUnsavedForm(dirty, busy)
function begin(item?: ProfileAddress) {
  timeError.value = ''
  editing.value = item?.id
  form.value = item
    ? {
        recipient: item.recipient ?? '',
        country: item.country || '',
        addressLine1: item.addressLine1 ?? '',
        addressLine2: item.addressLine2 ?? '',
        postalCode: item.postalCode || '',
        phone: item.phone || '',
        email: item.email || '',
        instructions: item.instructions || '',
        source: item.source || '',
        verifiedAt: item.verifiedAt?.replace(/Z$/, '') || '',
      }
    : empty()
  baseline.value = JSON.stringify(form.value)
  open.value = true
}
function edit(item?: ProfileAddress) {
  if (dirty.value)
    Dialog.warning({
      title: '放弃地址的未保存修改？',
      description: '切换编辑对象将放弃本次输入。',
      confirmText: '放弃并切换',
      cancelText: '继续填写',
      showCancel: true,
      onConfirm: () => begin(item),
    })
  else begin(item)
}
async function save() {
  if (disabled.value || !form.value.recipient.trim() || !form.value.addressLine2.trim()) return
  let verifiedAt: string | null
  timeError.value = ''
  try {
    verifiedAt = verifiedAtUtc(form.value.verifiedAt)
  } catch (cause) {
    timeError.value = cause instanceof Error ? cause.message : '核实时间无效。'
    return
  }
  const input: AddressInput = {
    ...form.value,
    country: form.value.country || null,
    addressLine1: form.value.addressLine1 || null,
    postalCode: form.value.postalCode || null,
    phone: form.value.phone || null,
    email: form.value.email || null,
    instructions: form.value.instructions || null,
    source: form.value.source || null,
    verifiedAt,
  }
  if (
    await props.perform(() =>
      referenceApi.saveAddress(props.profile.id, editing.value, {
        ...input,
        version: props.profile.version,
      }),
    )
  )
    open.value = false
}
function state(item: ProfileAddress) {
  Dialog.warning({
    title: item.deleted ? '恢复地址组？' : '删除地址组？',
    description: `${item.recipient || '未记录收件人'}：${postalAddressText(item, ' · ') || '未记录地址'}。${item.deleted ? '恢复后可重新选为默认地址，不自动设为默认。' : '新寄送时将不再推荐此地址。若它是默认地址，请重新指定。已有寄送记录保留原资料。'}`,
    confirmText: item.deleted ? '恢复地址' : '删除',
    confirmType: item.deleted ? 'primary' : 'danger',
    cancelText: '取消',
    showCancel: true,
    onConfirm: () =>
      props.perform(() =>
        referenceApi.addressState(props.profile.id, item.id, props.profile.version, !item.deleted),
      ),
  })
}
</script>
<template>
  <VCard title="完整地址组">
    <template #actions
      ><VButton size="sm" :disabled="disabled" @click="edit()">新增地址组</VButton></template
    >
    <p class="qsl-mb-3 qsl-text-xs qsl-text-gray-500">
      收件人和地址必填，其余资料按实际填写；最多一组默认地址，也可不设默认。不会从QTH或单个地址文本自动补全。
    </p>
    <div class="qsl-mb-4">
      <ListFilterToggle v-model:active="showDeleted">已删除地址</ListFilterToggle>
    </div>
    <VButton
      v-if="profile.defaultAddressId"
      size="sm"
      class="qsl-mb-3"
      :disabled="disabled || dirty"
      @click="perform(() => referenceApi.defaultAddress(profile.id, profile.version, null))"
      >清除默认地址</VButton
    >
    <VEmpty
      v-if="!visible.length"
      title="没有此状态的地址组"
      message="可切换删除筛选或新增完整地址组。"
    />
    <ul v-else class="qsl-divide-y qsl-divide-gray-100">
      <li v-for="item in visible" :key="item.id" class="qsl-space-y-2 qsl-py-4">
        <p class="qsl-break-words qsl-text-sm">
          <strong>{{ item.recipient || '未记录收件人' }}</strong> ·
          {{
            item.deleted ? '已删除' : profile.defaultAddressId === item.id ? '默认地址' : '普通地址'
          }}
        </p>
        <p class="qsl-whitespace-pre-wrap qsl-break-words qsl-text-sm">
          {{ postalAddressText(item) || '未记录地址' }}
        </p>
        <dl class="qsl-grid qsl-gap-2 qsl-text-xs qsl-text-gray-500 sm:qsl-grid-cols-2">
          <div>国家/地区：{{ item.country || '未填写' }}</div>
          <div>邮编：{{ item.postalCode || '未填写' }}</div>
          <div>电话：{{ item.phone || '未填写' }}</div>
          <div>邮箱：{{ item.email || '未填写' }}</div>
          <div class="qsl-break-words">说明：{{ item.instructions || '未填写' }}</div>
          <div class="qsl-break-words">来源：{{ item.source || '未填写' }}</div>
          <div>
            核实时间：{{
              item.verifiedAt
                ? displayTimeText(displayInstant(item.verifiedAt, timeZone))
                : '未核实'
            }}
          </div>
        </dl>
        <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
          <template v-if="!item.deleted"
            ><VButton size="sm" :disabled="disabled" @click="edit(item)">编辑整组</VButton
            ><VButton
              v-if="profile.defaultAddressId !== item.id"
              size="sm"
              :disabled="disabled || dirty"
              @click="
                perform(() => referenceApi.defaultAddress(profile.id, profile.version, item.id))
              "
              >设为默认</VButton
            ></template
          ><VButton
            :type="item.deleted ? 'default' : 'danger'"
            size="sm"
            :disabled="disabled || dirty"
            @click="state(item)"
            >{{ item.deleted ? '人工恢复' : '删除' }}</VButton
          >
        </div>
      </li>
    </ul>
    <form v-if="open" class="qsl-mt-4 qsl-max-w-3xl qsl-space-y-4" @submit.prevent="save">
      <VAlert
        v-if="timeError"
        :closable="false"
        type="error"
        title="请核对核实时间"
        :description="timeError"
      />
      <fieldset :disabled="disabled" class="qsl-space-y-4">
        <FormKit v-model="form.recipient" type="text" label="收件人 *" required :delay="0" />
        <PostalAddressFields
          v-model:country="form.country"
          v-model:address-line1="form.addressLine1"
          v-model:address-line2="form.addressLine2"
        />
        <div class="qsl-grid qsl-gap-4 sm:qsl-grid-cols-2">
          <FormKit v-model="form.postalCode" type="text" label="邮编" :delay="0" /><FormKit
            v-model="form.phone"
            type="tel"
            label="电话"
            :delay="0"
          /><FormKit v-model="form.email" type="email" label="邮箱" :delay="0" /><UtcDateTimePicker
            v-model="form.verifiedAt"
            label="核实时间（UTC）"
            help="未知时留空。"
          />
        </div>
        <FormKit v-model="form.instructions" type="textarea" label="邮寄说明" :delay="0" /><FormKit
          v-model="form.source"
          type="text"
          label="公共来源说明"
          :delay="0"
        />
        <VButton
          type="secondary"
          :disabled="!dirty || !form.recipient.trim() || !form.addressLine2.trim()"
          @click="save"
          >保存完整地址组</VButton
        >
      </fieldset>
    </form>
  </VCard>
</template>
