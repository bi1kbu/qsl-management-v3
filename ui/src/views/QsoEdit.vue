<script setup lang="ts">
import { Dialog, Toast, VAlert, VButton } from '@halo-dev/components'
import { computed, nextTick, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  api,
  writeFailure,
  type CallsignInstance,
  type Qso,
  type QsoInput,
  type RequestFailure,
} from '../api'
import AuditPendingNotice from '../components/AuditPendingNotice.vue'
import QsoFieldsForm from '../components/QsoFieldsForm.vue'
import RequestState from '../components/RequestState.vue'
import { qsoFormErrors, qsoToForm } from '../qso-form'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const router = useRouter()
const qsoId = computed(() => String(route.params.qsoId))
const { data, loading, failure, run } = useScopedRequest<Qso>()
const form = ref<QsoInput>()
const baseline = ref('')
const dirty = computed(() => !!form.value && JSON.stringify(form.value) !== baseline.value)
const saving = ref(false)
const errors = ref<string[]>([])
const errorsElement = ref<HTMLElement>()
useUnsavedForm(dirty, saving)
watch(failure, (value) => {
  if (value?.forbidden) emit('access-denied', value)
})

function accept(qso: Qso) {
  data.value = qso
  form.value = qsoToForm(qso)
  baseline.value = JSON.stringify(form.value)
}

async function load() {
  const record = await run(() => api.qso(props.instance.callsignId, qsoId.value))
  if (record) {
    accept(record)
    errors.value = []
  }
}
watch(qsoId, load, { immediate: true })

function reload() {
  if (dirty.value) {
    Dialog.warning({
      title: '重新读取已保存通联？',
      description: '将以服务器当前记录替换尚未保存的输入，请先保留需要核对的内容。',
      confirmText: '重新读取',
      cancelText: '保留输入',
      showCancel: true,
      onConfirm: load,
    })
  } else void load()
}

async function fail(error: unknown) {
  const result = writeFailure(error)
  errors.value = [result.message]
  if (result.forbidden) emit('access-denied', result)
  await nextTick()
  errorsElement.value?.focus()
}

async function save() {
  if (
    saving.value ||
    loading.value ||
    !form.value ||
    !data.value ||
    !props.instance.canWrite ||
    data.value.auditPending
  )
    return
  errors.value = qsoFormErrors(form.value)
  if (errors.value.length) {
    await nextTick()
    errorsElement.value?.focus()
    return
  }
  saving.value = true
  let saved = false
  try {
    accept(
      await api.updateQso(props.instance.callsignId, qsoId.value, {
        ...form.value,
        version: data.value.version,
      }),
    )
    saved = true
  } catch (error) {
    await fail(error)
  } finally {
    saving.value = false
  }
  if (saved) {
    Toast.success('通联已保存。')
    await router.push({
      name: 'QslQsoDetail',
      params: { qsoId: qsoId.value },
      query: { callsignId: props.instance.callsignId, page: route.query.page },
    })
  }
}

async function retryAudit() {
  if (saving.value || loading.value) return
  saving.value = true
  try {
    accept(await api.retryQsoAudit(props.instance.callsignId, qsoId.value))
    errors.value = []
  } catch (error) {
    await fail(error)
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <div class="qsl-max-w-5xl qsl-space-y-4">
    <RequestState :loading="loading" :failure="failure" @retry="reload" />
    <template v-if="data && form">
      <p class="qsl-text-xs qsl-text-gray-500">
        {{ instance.callsign }} · {{ data.qsoId }} · 编辑始终使用
        UTC。保存只更正本条通联，不修改已创建的卡片快照。
      </p>
      <AuditPendingNotice
        :pending="data.auditPending"
        :retrying="saving"
        :can-retry="instance.canWrite"
        @retry="retryAudit"
      />
      <VAlert
        v-if="!instance.canWrite"
        :closable="false"
        type="info"
        title="当前实例只读"
        description="可以查看通联，不能编辑。"
      />
      <div v-if="errors.length" ref="errorsElement" tabindex="-1">
        <VAlert :closable="false" type="error" title="请核对后继续" role="alert">
          <template #description
            ><ul class="qsl-list-disc qsl-pl-4">
              <li v-for="error in errors" :key="error">{{ error }}</li>
            </ul></template
          >
          <template #actions
            ><VButton :disabled="saving || loading" @click="reload"
              >重新读取并核对</VButton
            ></template
          >
        </VAlert>
      </div>
      <form class="qsl-space-y-4" novalidate @submit.prevent="save">
        <QsoFieldsForm
          v-model="form"
          :disabled="saving || loading || !instance.canWrite || data.auditPending"
        />
        <div class="qsl-flex qsl-flex-wrap qsl-items-center qsl-gap-3">
          <VButton
            v-if="instance.canWrite"
            type="secondary"
            :loading="saving"
            :disabled="saving || loading || !dirty || data.auditPending"
            @click="save"
            >保存更正</VButton
          >
          <VButton
            :disabled="saving || loading"
            :route="{
              name: 'QslQsoDetail',
              params: { qsoId },
              query: { callsignId: instance.callsignId, page: route.query.page },
            }"
            >返回详情</VButton
          >
        </div>
      </form>
    </template>
  </div>
</template>
