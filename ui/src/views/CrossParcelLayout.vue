<script setup lang="ts">
import { IconBookRead, VAlert, VPageHeader } from '@halo-dev/components'
import { onMounted } from 'vue'
import { RouterLink, RouterView, useRoute } from 'vue-router'
import type { RequestFailure } from '../api'
import { cardApi } from '../card-api'
import RequestState from '../components/RequestState.vue'
import PageHeaderContext from '../components/PageHeaderContext.vue'
import { useScopedRequest } from '../use-scoped-request'
const route = useRoute()
const scope = useScopedRequest<Awaited<ReturnType<typeof cardApi.instances>>>()
const load = () => scope.run(cardApi.instances)
onMounted(load)
function accessDenied(failure: RequestFailure) {
  scope.clear()
  scope.failure.value = failure
}
</script>
<template>
  <section class="qsl-min-w-0">
    <VPageHeader :title="String(route.meta.title || '跨呼号寄送')">
      <template #icon><IconBookRead /></template>
      <template #actions><PageHeaderContext scope="跨呼号" /></template>
    </VPageHeader>
    <div class="qsl-space-y-4 qsl-p-4">
      <RequestState
        :loading="scope.loading.value"
        :failure="scope.failure.value"
        @retry="load"
      /><template v-if="scope.data.value"
        ><VAlert
          v-if="!scope.data.value.canManageCrossParcels"
          type="warning"
          title="当前账号没有跨呼号寄送权限" /><template v-else
          ><nav class="qsl-flex qsl-gap-4 qsl-text-sm">
            <RouterLink :to="{ name: 'QslCrossParcels' }">包裹投递</RouterLink
            ><RouterLink :to="{ name: 'QslCrossParcelCreate' }">跨呼号打包</RouterLink>
          </nav>
          <RouterView v-slot="{ Component }"
            ><component
              :is="Component"
              :key="route.path"
              :instances="scope.data.value.items"
              :cross-instance="true"
              @access-denied="accessDenied" /></RouterView></template
      ></template>
    </div>
  </section>
</template>
