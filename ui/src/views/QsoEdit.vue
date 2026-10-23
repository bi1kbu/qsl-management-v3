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
import QsoIncompleteNotice from '../components/QsoIncompleteNotice.vue'
import QsoFieldsForm from '../components/QsoFieldsForm.vue'
import ReferencePendingNotice from '../components/ReferencePendingNotice.vue'
import RequestState from '../components/RequestState.vue'
import { qsoFormErrors, qsoMissingFields, qsoToForm } from '../qso-form'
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
const previousProfile = ref<{ id: string; subject: string }>()
const previousProfileNotice = ref<HTMLElement>()
const changedSubject = ref('')
const pendingPreviousProfile = ref<{ id: string; subject: string }>()
useUnsavedForm(dirty, saving)
watch(failure, (value) => {
  if (value?.forbidden) emit('access-denied', value)
})
watch(previousProfile, async (value) => {
  if (!value) return
  await nextTick()
  previousProfileNotice.value?.focus()
})

function accept(qso: Qso) {
  const previous = pendingPreviousProfile.value
  if (previous && qso.callSubject !== previous.subject) {
    previousProfile.value = previous
    changedSubject.value = qso.callSubject || '未知（已清空）'
  }
  data.value = qso
  form.value = qsoToForm(qso)
  baseline.value = JSON.stringify(form.value)
}

function dismissPreviousProfile() {
  previousProfile.value = undefined
  pendingPreviousProfile.value = undefined
}

async function load() {
  const record = await run(() => api.qso(props.instance.callsignId, qsoId.value))
  if (record) {
    accept(record)
    errors.value = []
  }
}
watch(
  qsoId,
  () => {
    previousProfile.value = undefined
    pendingPreviousProfile.value = undefined
    changedSubject.value = ''
    void load()
  },
  { immediate: true },
)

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

async function save(confirmedInput?: string) {
  if (
    saving.value ||
    loading.value ||
    !form.value ||
    !data.value ||
    !props.instance.permissions.p02Operate ||
    props.instance.blocked ||
    data.value.deleted ||
    data.value.auditPending ||
    data.value.referencePending
  )
    return
  const historical = data.value.importOrigin != null
  errors.value = qsoFormErrors(form.value, true)
  if (errors.value.length) {
    await nextTick()
    errorsElement.value?.focus()
    return
  }
  const missing = qsoMissingFields(form.value)
  const confirmationKey = JSON.stringify([
    props.instance.callsignId,
    qsoId.value,
    data.value.version,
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
  pendingPreviousProfile.value =
    !historical && data.value.callSubject && data.value.contactProfileId
      ? { id: data.value.contactProfileId, subject: data.value.callSubject }
      : undefined
  previousProfile.value = undefined
  changedSubject.value = ''
  let saved = false
  try {
    accept(
      await api.updateQso(props.instance.callsignId, qsoId.value, {
        ...form.value,
        version: data.value.version,
        confirmIncomplete: missing.length > 0,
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
    if (previousProfile.value) return
    await router.push({
      name: 'QslQsoDetail',
      params: { qsoId: qsoId.value },
      query: { callsignId: props.instance.callsignId, page: route.query.page },
    })
  }
}

async function retryAudit() {
  if (saving.value || loading.value || !props.instance.permissions.p02AuditRecovery) return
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

async function resumeReference() {
  if (
    saving.value ||
    loading.value ||
    !props.instance.permissions.p02Operate ||
    props.instance.blocked
  )
    return
  saving.value = true
  try {
    accept(await api.resumeQsoReference(props.instance.callsignId, qsoId.value))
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
    <template v-if="data && form && !data.deleted">
      <div v-if="previousProfile" ref="previousProfileNotice" tabindex="-1">
        <VAlert
          :closable="false"
          type="warning"
          title="通联主体已更正，原档案资料请按需核对"
          :description="`本条通联的主体已从 ${previousProfile.subject} 改为 ${changedSubject}。原档案中的曾用候选仍被保留；如有错误，可前往人工处理。其他日志及卡片不会自动修改。`"
        >
          <template #actions>
            <VButton
              :route="{ name: 'QslSharedProfileDetail', params: { profileId: previousProfile.id } }"
            >
              前往原呼号档案处理
            </VButton>
            <VButton @click="dismissPreviousProfile"> 暂不处理 </VButton>
          </template>
        </VAlert>
      </div>
      <p class="qsl-text-xs qsl-text-gray-500">
        {{ instance.callsign }} · {{ data.qsoId }} · 编辑始终使用
        UTC。保存只更正本条通联，不修改已创建的卡片快照，也不自动撤回原档案的曾用候选。
      </p>
      <VAlert
        v-if="data.importOrigin"
        :closable="false"
        type="info"
        title="历史导入通联"
        description="历史缺项可以继续保留未知；本次更正只保存本条通联事实，不补充共享档案。"
      />
      <QsoIncompleteNotice :input="form" />
      <AuditPendingNotice
        :pending="data.auditPending"
        :retrying="saving"
        :can-retry="instance.permissions.p02AuditRecovery"
        @retry="retryAudit"
      />
      <ReferencePendingNotice
        :pending="data.referencePending"
        :warnings="data.referenceWarnings"
        :retrying="saving"
        :can-retry="instance.permissions.p02Operate && !instance.blocked && !data.deleted"
        @retry="resumeReference"
      />
      <VAlert
        v-if="!instance.permissions.p02Operate"
        :closable="false"
        type="info"
        title="当前业务无操作权限"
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
      <form class="qsl-space-y-4" novalidate @submit.prevent="save()">
        <QsoFieldsForm
          v-model="form"
          :reference-enabled="!data.importOrigin"
          :allow-incomplete="true"
          :disabled="
            saving ||
            loading ||
            !instance.permissions.p02Operate ||
            instance.blocked ||
            data.auditPending ||
            data.referencePending
          "
        />
        <div class="qsl-flex qsl-flex-wrap qsl-items-center qsl-gap-3">
          <VButton
            v-if="instance.permissions.p02Operate"
            type="secondary"
            :loading="saving"
            :disabled="
              saving ||
              loading ||
              instance.blocked ||
              !dirty ||
              data.auditPending ||
              data.referencePending
            "
            @click="save()"
            >保存更正</VButton
          >
          <VButton
            :disabled="saving || loading"
            :route="{
              name: 'QslQsoDetail',
              params: { qsoId },
              query: { ...route.query, callsignId: instance.callsignId },
            }"
            >返回详情</VButton
          >
        </div>
      </form>
    </template>
    <template v-else-if="data?.deleted">
      <VAlert
        :closable="false"
        type="warning"
        title="此通联已软删除"
        description="已删除通联只能查看，不能编辑。软删除不会释放库存或删除已创建的卡片。"
      />
      <VButton
        :route="{
          name: 'QslQsoDetail',
          params: { qsoId },
          query: { ...route.query, callsignId: instance.callsignId },
        }"
        >返回通联详情</VButton
      >
    </template>
  </div>
</template>
