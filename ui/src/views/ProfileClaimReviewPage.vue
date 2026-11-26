<script setup lang="ts">
import { IconTeam, VAlert, VPageHeader } from '@halo-dev/components'
import { computed, onMounted, ref } from 'vue'
import { api } from '../api'
import PageHeaderContext from '../components/PageHeaderContext.vue'
import ProfileClaimReviews from '../components/ProfileClaimReviews.vue'
import RequestState from '../components/RequestState.vue'
import { useScopedRequest } from '../use-scoped-request'

const capabilities = useScopedRequest<Awaited<ReturnType<typeof api.instances>>>()
const denied = ref(false)
const canReview = computed(() => capabilities.data.value?.canCreate === true)
const load = () => capabilities.run(api.instances)
onMounted(load)

function reviewDenied() {
  capabilities.clear()
  denied.value = true
}
</script>

<template>
  <section class="qsl-min-w-0">
    <VPageHeader title="呼号认领审核">
      <template #icon><IconTeam /></template>
      <template #actions><PageHeaderContext scope="全站" /></template>
    </VPageHeader>
    <div class="qsl-space-y-4 qsl-p-4">
      <RequestState
        :loading="capabilities.loading.value"
        :failure="capabilities.failure.value"
        @retry="load"
      />
      <VAlert
        v-if="denied || capabilities.data.value?.canCreate === false"
        :closable="false"
        type="error"
        title="没有呼号认领审核权限"
        description="此功能由呼号管理员或超级管理员办理。"
      />
      <ProfileClaimReviews
        v-else-if="canReview"
        :superuser="capabilities.data.value?.canManageSiteGovernance === true"
        @denied="reviewDenied"
      />
    </div>
  </section>
</template>
