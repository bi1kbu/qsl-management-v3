<script setup lang="ts">
import { onScopeDispose, watch } from 'vue'
import type { RequestFailure } from '../api'
import { requestFailure } from '../request-failure'
import { referenceApi, type SharedProfile } from '../reference-api'
import { useScopedRequest } from '../use-scoped-request'
import RequestState from './RequestState.vue'

const props = defineProps<{ recipientCallsign: string; disabled?: boolean }>()
const email = defineModel<string>({ required: true })
const confirmed = defineModel<boolean>('confirmed', { required: true })
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure]; busy: [value: boolean] }>()
const profile = useScopedRequest<SharedProfile | null>()
let generation = 0
let timer: ReturnType<typeof setTimeout> | undefined
async function load() {
  const current = ++generation
  const call = props.recipientCallsign.trim()
  if (!call || props.disabled) {
    emit('busy', false)
    return
  }
  const original = email.value
  const value = await profile.run(async () => {
    try {
      return await referenceApi.lookupProfile(call)
    } catch (cause) {
      if (requestFailure(cause).status === 404) return null
      throw cause
    }
  })
  if (current !== generation) return
  emit('busy', false)
  if (email.value !== original || props.disabled) return
  if (value && !value.deleted && value.email && !original) email.value = value.email
}
watch(
  () => props.recipientCallsign,
  () => {
    generation++
    clearTimeout(timer)
    profile.clear()
    email.value = ''
    confirmed.value = false
    emit('busy', !!props.recipientCallsign.trim() && !props.disabled)
    timer = setTimeout(() => void load(), 300)
  },
  { immediate: true },
)
watch(email, () => (confirmed.value = false))
watch(profile.failure, (failure) => {
  if (failure?.forbidden) emit('access-denied', failure)
})
onScopeDispose(() => {
  generation++
  clearTimeout(timer)
  emit('busy', false)
})
</script>

<template>
  <div class="qsl-space-y-2">
    <FormKit
      v-model="email"
      type="email"
      label="本次通知邮箱（选填）"
      help="预填呼号档案联系邮箱，请核对后确认。可手动更换或清空；留空不生成邮件通知。"
      maxlength="320"
      :delay="0"
      :disabled="disabled"
    />
    <RequestState :loading="profile.loading.value" :failure="profile.failure.value" @retry="load" />
    <FormKit
      v-if="email.trim()"
      v-model="confirmed"
      type="checkbox"
      label="已核对本次通知邮箱"
      help="本次邮箱会随业务保存，后续档案变化不会修改本次通知。"
      :disabled="disabled"
      :delay="0"
    />
  </div>
</template>
