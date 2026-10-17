<script setup lang="ts">
import { VCard } from '@halo-dev/components'
import { computed, onMounted, watch } from 'vue'
import { RouterLink, RouterView, useRoute, useRouter } from 'vue-router'
import { api, type CallsignInstance } from '../api'
import RequestState from '../components/RequestState.vue'
import { useScopedRequest } from '../use-scoped-request'
import { useInstanceRouteScope } from '../use-instance-route-scope'

const route = useRoute()
const router = useRouter()
const callsignId = computed(() =>
  typeof route.query.callsignId === 'string' ? route.query.callsignId : '',
)
const instances = useScopedRequest<Awaited<ReturnType<typeof api.instances>>>()
const current = useScopedRequest<CallsignInstance>()
const loadInstances = () => instances.run(api.instances)
const loadCurrent = () =>
  callsignId.value ? current.run(() => api.instance(callsignId.value)) : current.clear()
onMounted(loadInstances)
watch(callsignId, loadCurrent, { immediate: true, flush: 'sync' })

useInstanceRouteScope(computed(() => Boolean(current.data.value)))

async function selectInstance(event: Event) {
  const select = event.target as HTMLSelectElement
  const nextId = select.value
  await router.push({ path: route.path, query: { callsignId: nextId } })
  select.value = callsignId.value
}
</script>

<template>
  <section class="qsl-page">
    <div class="qsl-context">
      <RequestState
        :loading="instances.loading.value"
        :failure="instances.failure.value"
        @retry="loadInstances"
      />
      <template v-if="instances.data.value">
        <label v-if="instances.data.value.items.length" class="qsl-field qsl-instance-selector">
          <span>当前呼号实例</span>
          <select :value="callsignId" @change="selectInstance">
            <option disabled value="">请选择实例</option>
            <option
              v-if="
                callsignId &&
                !instances.data.value.items.some((item) => item.callsignId === callsignId)
              "
              :value="callsignId"
            >
              所请求的实例：{{ callsignId }}
            </option>
            <option
              v-for="instance in instances.data.value.items"
              :key="instance.callsignId"
              :value="instance.callsignId"
            >
              {{ instance.callsign }} · {{ instance.callsignId }} ·
              {{ instance.createdAt.slice(0, 10) }}
            </option>
          </select>
        </label>
        <div v-else class="qsl-state">
          <h2>尚无可访问的呼号实例</h2>
          <RouterLink
            v-if="instances.data.value.canCreate"
            :to="{ name: 'QslTeam' }"
            class="qsl-link"
            >前往团队管理创建我方呼号</RouterLink
          >
          <p v-else>请联系呼号管理员。</p>
        </div>
      </template>
    </div>
    <div v-if="callsignId" class="qsl-content">
      <RequestState
        :loading="current.loading.value"
        :failure="current.failure.value"
        @retry="loadCurrent"
      />
      <template v-if="current.data.value && instances.data.value">
        <div class="qsl-breadcrumb">
          <RouterLink :to="{ name: 'QslContactsOverview', query: { callsignId } }"
            >通联业务</RouterLink
          >
          <span v-if="route.meta.title !== '通联业务'"> / {{ route.meta.title }}</span>
          <span v-if="!current.data.value.canWrite" class="qsl-muted"> · 只读</span>
        </div>
        <RouterView v-slot="{ Component }">
          <component :is="Component" :key="callsignId" :instance="current.data.value" />
        </RouterView>
      </template>
    </div>
    <div v-else-if="instances.data.value?.items.length" class="qsl-content">
      <VCard title="先选择呼号实例"
        ><p>请选择本次办理通联业务的实例。相同呼号的不同实例拥有各自独立的记录。</p></VCard
      >
    </div>
  </section>
</template>
