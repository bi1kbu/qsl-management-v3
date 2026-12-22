<script setup lang="ts">
import { postalAddressText } from '../postal-address'
import { Dialog, VButton, VEmpty } from '@halo-dev/components'
import { onScopeDispose, ref, watch } from 'vue'
import { bureauApi, type Bureau, type BureauPage } from '../bureau-api'
import type { PostalContact } from '../parcel-api'
import { useScopedRequest } from '../use-scoped-request'
import { requestFailure, type RequestFailure } from '../request-failure'
import RequestState from './RequestState.vue'
import ListPagination from './ListPagination.vue'
const props = defineProps<{ disabled: boolean }>()
const emit = defineEmits<{
  selected: [value: Bureau, contact: PostalContact]
  'access-denied': [failure: RequestFailure]
}>()
const query = ref('')
const applied = ref('')
const page = ref(1)
const records = useScopedRequest<BureauPage>()
const checking = ref(false)
let revision = 0
onScopeDispose(() => {
  revision++
})
const load = () =>
  records.run(() =>
    bureauApi.list({
      query: applied.value,
      enabled: true,
      deleted: false,
      page: page.value,
      size: 20,
    }),
  )
watch(page, load)
watch(records.failure, (failure) => {
  if (failure?.forbidden) emit('access-denied', failure)
})
function search() {
  if (props.disabled) return
  applied.value = query.value
  page.value = 1
  void load()
}
async function select(displayed: Bureau) {
  if (props.disabled || checking.value) return
  checking.value = true
  const currentRevision = revision
  try {
    const current = await bureauApi.get(displayed.id)
    if (currentRevision !== revision || props.disabled) return
    if (!current.enabled || current.deleted || current.auditPending) {
      Dialog.warning({
        title: '卡片局当前不可选用',
        description: '请重新读取正式名录，当前输入保留。',
      })
      return
    }
    Dialog.warning({
      title: '使用此卡片局的中转资料？',
      description: `${current.name}；${current.recipient}；${postalAddressText(current, ' · ')}。将替换本次包裹的收件资料，选用后仍可更正。每组最终收卡人的邮箱请分别填写。`,
      confirmText: '使用中转资料',
      cancelText: '保留当前填写',
      showCancel: true,
      onConfirm: () => {
        if (currentRevision !== revision || props.disabled) return
        emit('selected', current, {
          recipient: current.recipient,
          addressLine1: current.addressLine1,
          addressLine2: current.addressLine2,
          postalCode: current.postalCode,
          country: current.country,
          phone: current.phone,
          email: null,
        })
      },
    })
  } catch (cause) {
    if (currentRevision !== revision) return
    const failure = requestFailure(cause)
    if (failure.forbidden) emit('access-denied', failure)
    else Dialog.error({ title: '读取卡片局失败', description: failure.message })
  } finally {
    checking.value = false
  }
}
</script>
<template>
  <div class="qsl-space-y-3 qsl-rounded qsl-border qsl-border-gray-100 qsl-p-4">
    <FormKit
      v-model="query"
      type="search"
      label="查找正式卡片局"
      :disabled="disabled || checking"
      :delay="0"
    />
    <VButton :disabled="disabled || checking" @click="search">查询可用卡片局</VButton>
    <RequestState
      :loading="records.loading.value || checking"
      :failure="records.failure.value"
      @retry="load"
    />
    <template v-if="records.data.value"
      ><VEmpty
        v-if="!records.data.value.items.length"
        title="没有可选正式卡片局"
        message="请先维护已启用的正式名录。" />
      <div
        v-for="bureau in records.data.value.items"
        :key="bureau.id"
        class="qsl-space-y-1 qsl-border-b qsl-py-3 qsl-text-sm"
      >
        <p>
          {{ bureau.name }} · {{ bureau.country || '国家/地区未记录' }} ·
          {{ bureau.serviceArea || '服务范围未记录' }}
        </p>
        <p class="qsl-whitespace-pre-wrap">
          {{ bureau.recipient }} · {{ postalAddressText(bureau) }}
        </p>
        <p v-if="bureau.instructions">说明：{{ bureau.instructions }}</p>
        <VButton :disabled="disabled || checking || bureau.auditPending" @click="select(bureau)"
          >选用并核对此卡片局</VButton
        >
      </div>
      <ListPagination
        :page="page"
        :size="records.data.value.size"
        :total="records.data.value.total"
        :disabled="disabled || checking"
        @change="page = $event"
    /></template>
  </div>
</template>
