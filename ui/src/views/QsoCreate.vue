<script setup lang="ts">
import { VAlert, VButton } from '@halo-dev/components'
import { computed, nextTick, ref } from 'vue'
import { RouterLink } from 'vue-router'
import { api, writeFailure, type CallsignInstance, type RequestFailure } from '../api'
import QsoFieldsForm from '../components/QsoFieldsForm.vue'
import { emptyQso, qsoFormErrors } from '../qso-form'
import { createSubmission } from '../submission'
import { useUnsavedForm } from '../use-unsaved-form'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const form = ref(emptyQso(props.instance.callsign))
const initialBody = JSON.stringify(form.value)
const dirty = computed(() => JSON.stringify(form.value) !== initialBody)
const saving = ref(false)
const errors = ref<string[]>([])
const errorsElement = ref<HTMLElement>()
const savedId = ref('')
const savedAuditPending = ref(false)
const submission = createSubmission()
useUnsavedForm(dirty, saving)

async function save() {
  if (saving.value || !props.instance.canWrite) return
  errors.value = qsoFormErrors(form.value)
  if (errors.value.length) {
    await nextTick()
    errorsElement.value?.focus()
    return
  }
  saving.value = true
  savedId.value = ''
  const input = { ...form.value }
  try {
    const saved = await api.createQso(props.instance.callsignId, {
      ...input,
      requestId: submission.forBody(input),
    })
    savedId.value = saved.qsoId
    savedAuditPending.value = saved.auditPending
    submission.reset()
    form.value = emptyQso(props.instance.callsign)
  } catch (error) {
    const failure = writeFailure(error)
    errors.value = [failure.message]
    if (failure.forbidden) emit('access-denied', failure)
    await nextTick()
    errorsElement.value?.focus()
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <div class="qsl-max-w-5xl qsl-space-y-4">
    <p class="qsl-text-xs qsl-text-gray-500">
      活动：{{ instance.defaultActivity.name }} · 保存到 {{ instance.callsign }}
    </p>
    <VAlert
      :closable="false"
      v-if="!instance.canWrite"
      type="info"
      title="当前实例只读"
      description="当前账号可以查看通联记录，不能录入日志。"
    />
    <form v-else class="qsl-space-y-4" novalidate @submit.prevent="save">
      <VAlert
        :closable="false"
        v-if="savedId"
        :type="savedAuditPending ? 'warning' : 'success'"
        :title="savedAuditPending ? '通联已保存，审计待补记。' : '通联已保存，可继续录入下一条。'"
        role="status"
      >
        <template #description>
          <RouterLink
            :to="{
              name: 'QslQsoDetail',
              params: { qsoId: savedId },
              query: { callsignId: instance.callsignId },
            }"
            class="qsl-text-sm qsl-underline qsl-underline-offset-2"
            >查看已保存通联 →</RouterLink
          >
        </template>
      </VAlert>
      <div v-if="errors.length" ref="errorsElement" tabindex="-1">
        <VAlert :closable="false" type="error" title="请核对后重新保存" role="alert">
          <template #description>
            <ul class="qsl-list-disc qsl-space-y-1 qsl-pl-4">
              <li v-for="error in errors" :key="error">{{ error }}</li>
            </ul>
          </template>
        </VAlert>
      </div>
      <QsoFieldsForm v-model="form" :disabled="saving" />
      <div class="qsl-flex qsl-flex-wrap qsl-items-center qsl-gap-3">
        <VButton type="secondary" :loading="saving" :disabled="saving || !dirty" @click="save"
          >保存通联</VButton
        >
        <span class="qsl-text-xs qsl-text-gray-500">{{
          saving ? '正在保存，请等待结果。' : '保存后可继续录入；离开未保存内容前会再次提醒。'
        }}</span>
      </div>
    </form>
  </div>
</template>
