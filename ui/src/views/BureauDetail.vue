<script setup lang="ts">
import { postalAddressText } from '../postal-address'
import {
  Dialog,
  IconBookRead,
  Toast,
  VAlert,
  VButton,
  VCard,
  VPageHeader,
} from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { bureauApi, type Bureau, type BureauInput } from '../bureau-api'
import { verifiedAtUtc } from '../reference-form'
import { writeFailure } from '../request-failure'
import { createSubmission } from '../submission'
import { displayInstant, displayTimeText } from '../time-display'
import { useReferenceDetail } from '../use-reference-detail'
import { useScopedRequest } from '../use-scoped-request'
import { useTimeDisplay } from '../use-time-display'
import { useUnsavedForm } from '../use-unsaved-form'
import AuditPendingNotice from '../components/AuditPendingNotice.vue'
import BureauFields from '../components/BureauFields.vue'
import RequestState from '../components/RequestState.vue'
import PageHeaderContext from '../components/PageHeaderContext.vue'

const route = useRoute()
const router = useRouter()
const creating = computed(() => route.name === 'QslBureauCreate')
const id = computed(() => String(route.params.bureauId || ''))
const detail = useReferenceDetail(() => bureauApi.get(id.value))
const capability = useScopedRequest<Awaited<ReturnType<typeof bureauApi.list>>>()
const saving = ref(false)
const busy = computed(() => saving.value || detail.busy.value)
const error = ref('')
const { timeZone } = useTimeDisplay()
const submission = createSubmission()

function empty(): BureauInput {
  return {
    name: '',
    country: '',
    recipient: '',
    addressLine1: '',
    addressLine2: '',
    postalCode: '',
    serviceArea: '',
    phone: '',
    email: '',
    instructions: '',
    verifiedAt: '',
    enabled: false,
  }
}
const form = ref(empty())
const original = ref(JSON.stringify(form.value))
const dirty = computed(() => JSON.stringify(form.value) !== original.value)
const canManage = computed(() =>
  creating.value
    ? capability.data.value?.canManage === true
    : detail.data.value?.canManage === true,
)
const disabled = computed(
  () =>
    busy.value ||
    !canManage.value ||
    (!creating.value &&
      (!detail.data.value || detail.data.value.deleted || detail.data.value.auditPending)),
)
useUnsavedForm(dirty, busy)

function resetForm(item?: Bureau) {
  form.value = item
    ? {
        name: item.name,
        country: item.country || '',
        recipient: item.recipient,
        addressLine1: item.addressLine1 ?? '',
        addressLine2: item.addressLine2,
        postalCode: item.postalCode || '',
        serviceArea: item.serviceArea || '',
        phone: item.phone || '',
        email: item.email || '',
        instructions: item.instructions || '',
        verifiedAt: item.verifiedAt?.replace(/Z$/, '') || '',
        enabled: item.enabled,
      }
    : empty()
  original.value = JSON.stringify(form.value)
}
async function load() {
  if (creating.value)
    return capability.run(() => bureauApi.list({ query: '', deleted: false, page: 1, size: 1 }))
  const result = await detail.load()
  if (result && !dirty.value) resetForm(result)
}
watch(
  [creating, id],
  async () => {
    detail.clear()
    detail.error.value = ''
    capability.clear()
    error.value = ''
    submission.reset()
    resetForm()
    await load()
  },
  { immediate: true },
)

async function save() {
  if (disabled.value) return
  error.value = ''
  if (
    ![form.value.name, form.value.country, form.value.recipient, form.value.addressLine2].every(
      (value) => value.trim(),
    )
  ) {
    error.value = '请填写卡片局名称、国家/地区、收件名称和详细地址，停用时也须填写完整。'
    return
  }
  let verifiedAt: string | null
  try {
    verifiedAt = verifiedAtUtc(form.value.verifiedAt || '')
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '核实时间无效。'
    return
  }
  const input: BureauInput = {
    ...form.value,
    addressLine1: form.value.addressLine1 || null,
    postalCode: form.value.postalCode || null,
    serviceArea: form.value.serviceArea || null,
    phone: form.value.phone || null,
    email: form.value.email || null,
    instructions: form.value.instructions || null,
    verifiedAt,
  }
  if (!creating.value) {
    const item = detail.data.value
    if (
      item &&
      (await detail.perform(() => bureauApi.update(item.id, { ...input, version: item.version })))
    )
      resetForm(detail.data.value)
    return
  }
  saving.value = true
  try {
    const result = await bureauApi.create({ ...input, requestId: submission.forBody(input) })
    resetForm(result)
    submission.reset()
    Toast.success(result.auditPending ? '卡片局已保存，审计待补记。' : '卡片局已保存。')
    saving.value = false
    await router.replace({ name: 'QslBureauDetail', params: { bureauId: result.id } })
  } catch (cause) {
    const failure = writeFailure(cause)
    error.value = failure.message
    if (failure.forbidden) {
      capability.clear()
      capability.failure.value = failure
    }
  } finally {
    saving.value = false
  }
}
function state() {
  const item = detail.data.value
  if (!item || !item.canManage || busy.value || item.auditPending || dirty.value) return
  Dialog.warning({
    title: item.deleted ? '恢复卡片局？' : '删除卡片局？',
    description: `${item.name}：${item.deleted ? '恢复后可重新在名录查看；启用的卡片局可用于新包裹。' : '将从名录和新寄送选项中隐藏，已有寄送记录保留原资料。'}`,
    confirmText: item.deleted ? '恢复卡片局' : '删除',
    confirmType: item.deleted ? 'primary' : 'danger',
    cancelText: '取消',
    showCancel: true,
    onConfirm: () => detail.perform(() => bureauApi.state(item.id, item.version, !item.deleted)),
  })
}
</script>

<template>
  <section class="qsl-min-w-0">
    <VPageHeader :title="creating ? '新建卡片局' : '卡片局详情'">
      <template #icon><IconBookRead /></template>
      <template #actions><PageHeaderContext scope="公共资料" /></template>
    </VPageHeader>
    <div class="qsl-space-y-4 qsl-p-4">
      <RequestState
        v-if="creating"
        :loading="capability.loading.value"
        :failure="capability.failure.value"
        @retry="load"
      />
      <RequestState
        v-else
        :loading="detail.loading.value"
        :failure="detail.failure.value"
        @retry="load"
      />
      <VAlert v-if="error" :closable="false" type="error" title="保存未完成" :description="error" />
      <VAlert
        v-if="detail.error.value"
        :closable="false"
        type="error"
        title="请核对处理结果"
        :description="detail.error.value"
      >
        <template #actions
          ><VButton :disabled="busy" @click="detail.refresh">重新读取并核对</VButton></template
        >
      </VAlert>
      <VAlert
        v-if="creating && capability.data.value && !canManage"
        :closable="false"
        type="info"
        title="当前账号仅可查看卡片局"
        description="维护正式卡片局需要呼号管理员及以上角色。"
      />
      <template v-if="!creating && detail.data.value">
        <AuditPendingNotice
          :pending="detail.data.value.auditPending"
          :retrying="busy"
          :can-retry="canManage && !busy"
          @retry="detail.perform(() => bureauApi.retryAudit(id))"
        />
        <VCard :title="detail.data.value.name">
          <p class="qsl-mb-3 qsl-text-xs qsl-text-gray-500">
            {{ detail.data.value.enabled ? '启用' : '停用'
            }}{{ detail.data.value.deleted ? ' · 已删除' : '' }}
          </p>
          <dl class="qsl-mb-4 qsl-grid qsl-gap-2 qsl-text-xs qsl-text-gray-500 sm:qsl-grid-cols-2">
            <div>
              创建人：{{ detail.data.value.createdBy || '未记录' }} ·
              {{
                detail.data.value.createdAt
                  ? displayTimeText(displayInstant(detail.data.value.createdAt, timeZone))
                  : '未记录'
              }}
            </div>
            <div>
              更新人：{{ detail.data.value.updatedBy || '未记录' }} ·
              {{
                detail.data.value.updatedAt
                  ? displayTimeText(displayInstant(detail.data.value.updatedAt, timeZone))
                  : '未记录'
              }}
            </div>
            <div>
              最近核实时间：{{
                detail.data.value.verifiedAt
                  ? displayTimeText(displayInstant(detail.data.value.verifiedAt, timeZone))
                  : '未记录'
              }}
            </div>
          </dl>
          <dl
            v-if="!canManage"
            class="qsl-grid qsl-gap-4 qsl-break-words qsl-text-sm sm:qsl-grid-cols-2"
          >
            <div>
              <dt class="qsl-text-gray-500">国家/地区</dt>
              <dd>{{ detail.data.value.country || '未记录' }}</dd>
            </div>
            <div>
              <dt class="qsl-text-gray-500">收件名称</dt>
              <dd>{{ detail.data.value.recipient }}</dd>
            </div>
            <div class="sm:qsl-col-span-2">
              <dt class="qsl-text-gray-500">完整中转地址</dt>
              <dd class="qsl-whitespace-pre-wrap">{{ postalAddressText(detail.data.value) }}</dd>
            </div>
            <div>
              <dt class="qsl-text-gray-500">邮编</dt>
              <dd>{{ detail.data.value.postalCode || '未填写' }}</dd>
            </div>
            <div>
              <dt class="qsl-text-gray-500">服务范围</dt>
              <dd class="qsl-whitespace-pre-wrap">
                {{ detail.data.value.serviceArea || '未填写' }}
              </dd>
            </div>
            <div>
              <dt class="qsl-text-gray-500">电话</dt>
              <dd>{{ detail.data.value.phone || '未填写' }}</dd>
            </div>
            <div>
              <dt class="qsl-text-gray-500">邮箱</dt>
              <dd>{{ detail.data.value.email || '未填写' }}</dd>
            </div>
            <div class="sm:qsl-col-span-2">
              <dt class="qsl-text-gray-500">接收说明</dt>
              <dd class="qsl-whitespace-pre-wrap">
                {{ detail.data.value.instructions || '未填写' }}
              </dd>
            </div>
          </dl>
          <form v-else class="qsl-max-w-3xl qsl-space-y-4" @submit.prevent="save">
            <fieldset :disabled="disabled" class="qsl-space-y-4">
              <BureauFields v-model="form" />
              <VButton type="secondary" :disabled="!dirty || disabled" :loading="busy" @click="save"
                >保存卡片局</VButton
              >
            </fieldset>
          </form>
          <VButton
            v-if="canManage"
            :type="detail.data.value.deleted ? 'default' : 'danger'"
            class="qsl-mt-4"
            :disabled="busy || detail.data.value.auditPending || dirty"
            @click="state"
            >{{ detail.data.value.deleted ? '人工恢复卡片局' : '删除卡片局' }}</VButton
          >
        </VCard>
      </template>
      <VCard v-if="creating && canManage" title="新建正式卡片局">
        <form class="qsl-max-w-3xl qsl-space-y-4" @submit.prevent="save">
          <fieldset :disabled="disabled" class="qsl-space-y-4">
            <BureauFields v-model="form" />
            <VButton type="secondary" :disabled="disabled" :loading="busy" @click="save"
              >保存卡片局</VButton
            >
          </fieldset>
        </form>
      </VCard>
      <VButton :disabled="busy" :route="{ name: 'QslBureaus' }">返回卡片局名录</VButton>
    </div>
  </section>
</template>
