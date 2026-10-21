<script setup lang="ts">
import { IconTeam, VAlert, VPageHeader } from '@halo-dev/components'
import { computed, onMounted, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { api, type CallsignInstance, type RequestFailure } from '../api'
import CallsignGrants from './CallsignGrants.vue'
import RequestState from '../components/RequestState.vue'
import TimeDisplaySwitch from '../components/TimeDisplaySwitch.vue'
import { useScopedRequest } from '../use-scoped-request'
const route = useRoute()
const router = useRouter()
const instances = useScopedRequest<Awaited<ReturnType<typeof api.instances>>>()
const current = useScopedRequest<CallsignInstance>()
const id = computed(() =>
  typeof route.query.callsignId === 'string' ? route.query.callsignId : '',
)
async function loadCurrent() {
  current.clear()
  if (id.value && instances.data.value?.canManageSiteGrants)
    await current.run(() => api.instance(id.value))
}
async function load() {
  await instances.run(api.instances)
  await loadCurrent()
}
onMounted(load)
watch(id, loadCurrent)
function denied(failure: RequestFailure) {
  current.clear()
  instances.clear()
  instances.failure.value = failure
}
function select(event: Event) {
  const element = event.target as HTMLSelectElement
  void router.push({ query: { callsignId: element.value } }).then(() => {
    element.value = id.value
  })
}
</script>
<template>
  <section class="qsl-min-w-0">
    <VPageHeader title="授权管理"
      ><template #icon><IconTeam /></template
    ></VPageHeader>
    <div class="qsl-space-y-4 qsl-p-4">
      <TimeDisplaySwitch />
      <p class="qsl-text-xs qsl-text-gray-500">范围：团队（站点） · 按实例管理共享授权</p>
      <RequestState
        :loading="instances.loading.value"
        :failure="instances.failure.value"
        @retry="load"
      />
      <template v-if="instances.data.value">
        <VAlert
          v-if="!instances.data.value.canManageSiteGrants"
          :closable="false"
          type="warning"
          title="无权管理团队授权"
          description="此入口仅向超管开放。"
        />
        <template v-else>
          <label class="qsl-block qsl-max-w-3xl"
            ><span class="qsl-mb-2 qsl-block qsl-text-sm">目标呼号实例</span
            ><select
              :value="id"
              class="qsl-h-9 qsl-w-full qsl-rounded qsl-border qsl-border-gray-300 qsl-bg-white qsl-px-3"
              @change="select"
            >
              <option value="" disabled>请选择实例</option>
              <option
                v-for="instance in instances.data.value.items"
                :key="instance.callsignId"
                :value="instance.callsignId"
              >
                {{ instance.callsign }} · {{ instance.callsignId }}
              </option>
            </select></label
          >
          <RequestState
            :loading="current.loading.value"
            :failure="current.failure.value"
            @retry="loadCurrent"
          />
          <CallsignGrants
            v-if="current.data.value"
            :key="current.data.value.callsignId"
            :instance="current.data.value"
            @access-denied="denied"
          />
        </template>
      </template>
    </div>
  </section>
</template>
