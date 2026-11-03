<script setup lang="ts">
import { IconBookRead, VPageHeader } from '@halo-dev/components'
import { watch } from 'vue'
import { RouterLink, RouterView, useRoute } from 'vue-router'
import type { RequestFailure } from '../api'
import { auditApi } from '../audit-api'
import RequestState from '../components/RequestState.vue'
import TimeDisplaySwitch from '../components/TimeDisplaySwitch.vue'
import { useScopedRequest } from '../use-scoped-request'
import { auditContextRouteKey } from '../audit-query'

const route = useRoute()
const scope = useScopedRequest<Awaited<ReturnType<typeof auditApi.instances>>>()
const load = () => scope.run(auditApi.instances)
watch(() => auditContextRouteKey(route), load, { immediate: true, flush: 'sync' })
function accessDenied(failure: RequestFailure) {
  scope.clear()
  scope.failure.value = failure
}
</script>

<template>
  <section class="qsl-min-w-0">
    <VPageHeader :title="String(route.meta.title || '全站审计')">
      <template #icon><IconBookRead /></template>
    </VPageHeader>
    <div class="qsl-space-y-4 qsl-p-4">
      <TimeDisplaySwitch />
      <p class="qsl-text-xs qsl-text-gray-500">范围：团队（站点） · 仅超级管理员核查</p>
      <RequestState :loading="scope.loading.value" :failure="scope.failure.value" @retry="load" />
      <template v-if="scope.data.value">
        <nav
          v-if="route.name !== 'QslSiteAuditOverview'"
          aria-label="全站审计导航"
          class="qsl-text-xs qsl-text-gray-500"
        >
          <RouterLink :to="{ name: 'QslSiteAuditOverview' }" class="hover:qsl-underline"
            >全站审计</RouterLink
          >
          <span> / {{ route.meta.title }}</span>
        </nav>
        <RouterView v-slot="{ Component }">
          <component
            :is="Component"
            :key="route.path"
            :instances="scope.data.value"
            @access-denied="accessDenied"
          />
        </RouterView>
      </template>
    </div>
  </section>
</template>
