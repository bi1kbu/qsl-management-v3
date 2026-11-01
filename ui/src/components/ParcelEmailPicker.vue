<script setup lang="ts">
import { VButton } from '@halo-dev/components'
import { computed, watch } from 'vue'
import type { RequestFailure } from '../api'
import { referenceApi, type SharedProfile } from '../reference-api'
import { useScopedRequest } from '../use-scoped-request'
import { requestFailure } from '../request-failure'
import RequestState from './RequestState.vue'
const props = defineProps<{ recipientCallsign: string; disabled: boolean }>()
const email = defineModel<string>({ required: true })
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const profile = useScopedRequest<SharedProfile | null>()
const candidates = computed(() => {
  const value = profile.data.value
  if (!value || value.deleted) return []
  return [
    { email: value.email, source: '共享档案邮箱' },
    ...value.addresses
      .filter((address) => !address.deleted)
      .map((address) => ({ email: address.email, source: `地址组 · ${address.recipient}` })),
  ].filter((candidate) => candidate.email)
})
watch(() => props.recipientCallsign, profile.clear)
watch(profile.failure, (failure) => {
  if (failure?.forbidden) emit('access-denied', failure)
})
async function load() {
  if (props.disabled || !props.recipientCallsign.trim()) return
  await profile.run(async () => {
    try {
      return await referenceApi.lookupProfile(props.recipientCallsign.trim().toUpperCase())
    } catch (cause) {
      if (requestFailure(cause).status === 404) return null
      throw cause
    }
  })
}
</script>
<template>
  <FormKit
    v-model="email"
    type="email"
    label="本组本次邮箱（选填）"
    help="不同组分别保存。无邮箱不影响寄送或主动确认；本期不发送自动邮件。"
    :disabled="disabled"
    maxlength="320"
    :delay="0"
  />
  <VButton
    size="sm"
    :disabled="disabled || profile.loading.value || !recipientCallsign.trim()"
    @click="load"
    >查询本组邮箱候选</VButton
  >
  <RequestState :loading="profile.loading.value" :failure="profile.failure.value" @retry="load" />
  <p v-if="profile.data.value === null" class="qsl-text-xs qsl-text-gray-500">
    没有此主体档案，可手填或留空。
  </p>
  <div
    v-for="(candidate, index) in candidates"
    :key="index"
    class="qsl-flex qsl-flex-wrap qsl-items-center qsl-gap-2 qsl-py-1 qsl-text-sm"
  >
    <span>{{ candidate.source }}：{{ candidate.email }}</span
    ><VButton size="sm" :disabled="disabled" @click="email = candidate.email || ''"
      >明确选用此邮箱</VButton
    >
  </div>
</template>
