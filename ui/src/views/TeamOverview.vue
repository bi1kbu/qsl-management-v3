<script setup lang="ts">
import {
  IconArrowRight,
  IconDatabase2Line,
  IconForbidLine,
  IconGrid,
  IconHistoryLine,
  IconShieldUser,
  IconTeam,
  IconTimerLine,
  VButton,
  VCard,
  VPageHeader,
} from '@halo-dev/components'
import { computed, onMounted } from 'vue'
import { RouterLink } from 'vue-router'
import { api } from '../api'
import PageHeaderContext from '../components/PageHeaderContext.vue'
import RequestState from '../components/RequestState.vue'
import { governanceApi } from '../governance-api'
import { useScopedRequest } from '../use-scoped-request'

const { data, loading, failure, run } =
  useScopedRequest<Awaited<ReturnType<typeof api.instances>>>()
const governance = useScopedRequest<Awaited<ReturnType<typeof governanceApi.list>>>()
const busy = computed(() => loading.value || governance.loading.value)
const summary = computed(() => {
  if (!data.value) return undefined
  if (data.value.canManageSiteGovernance) {
    const items = governance.data.value?.items
    if (!items) return undefined
    return [
      { label: '全部实例', count: items.length, icon: IconGrid },
      {
        label: '创建未完成',
        count: items.filter((item) => !item.ready).length,
        icon: IconTimerLine,
      },
      { label: '已封锁', count: items.filter((item) => item.blocked).length, icon: IconForbidLine },
      {
        label: '所有者待绑定',
        count: items.filter((item) => item.ownerBindingRequired).length,
        icon: IconShieldUser,
      },
      {
        label: '审计待补记',
        count: items.filter((item) => item.auditPending).length,
        icon: IconHistoryLine,
      },
    ]
  }
  return [
    {
      label: '可访问实例',
      count: data.value.items.length + data.value.incompleteItems.length,
      icon: IconGrid,
    },
    { label: '创建未完成', count: data.value.incompleteItems.length, icon: IconTimerLine },
    {
      label: '已封锁',
      count: data.value.items.filter((item) => item.blocked).length,
      icon: IconForbidLine,
    },
  ]
})

async function loadGovernance() {
  if (!data.value?.canManageSiteGovernance) return
  await governance.run(governanceApi.list)
  if (governance.failure.value?.forbidden) {
    const denied = governance.failure.value
    governance.clear()
    data.value = undefined
    failure.value = denied
  }
}

async function load() {
  if (busy.value) return
  governance.clear()
  const result = await run(api.instances)
  if (result?.canManageSiteGovernance) await loadGovernance()
}

onMounted(load)
</script>

<template>
  <section class="qsl-min-w-0">
    <VPageHeader title="团队管理">
      <template #icon><IconTeam /></template>
      <template #actions><PageHeaderContext scope="全站" /></template>
    </VPageHeader>
    <div class="qsl-space-y-2 qsl-p-4">
      <RequestState :loading="loading" :failure="failure" @retry="load" />
      <template v-if="data">
        <RequestState
          :loading="governance.loading.value"
          :failure="governance.failure.value"
          @retry="loadGovernance"
        />
        <div
          v-if="summary"
          class="qsl-grid qsl-grid-cols-2 qsl-gap-2"
          :class="data.canManageSiteGovernance ? 'lg:qsl-grid-cols-5' : 'lg:qsl-grid-cols-3'"
          role="group"
          aria-label="实例概况"
        >
          <VCard
            v-for="item in summary"
            :key="item.label"
            class="qsl-overview-card"
            :body-class="['qsl-overview-stat']"
          >
            <span class="qsl-overview-stat-icon" aria-hidden="true">
              <component :is="item.icon" class="qsl-h-5 qsl-w-5" />
            </span>
            <dl class="qsl-min-w-0">
              <dt class="qsl-overview-stat-label">{{ item.label }}</dt>
              <dd class="qsl-overview-stat-value">{{ item.count }}</dd>
            </dl>
          </VCard>
        </div>
        <VCard class="qsl-overview-card">
          <template #header>
            <div class="qsl-overview-heading">快捷访问</div>
          </template>
          <div class="qsl-grid qsl-grid-cols-1 qsl-gap-2 sm:qsl-grid-cols-3">
            <RouterLink :to="{ name: 'QslInstanceManagement' }" class="qsl-overview-shortcut">
              <span class="qsl-overview-shortcut-icon" aria-hidden="true">
                <IconGrid class="qsl-h-4 qsl-w-4" />
              </span>
              <span class="qsl-overview-shortcut-title">实例管理</span>
              <IconArrowRight class="qsl-overview-shortcut-arrow" aria-hidden="true" />
            </RouterLink>
            <RouterLink
              v-if="data.canManageSiteGrants"
              :to="{ name: 'QslTeamGrants' }"
              class="qsl-overview-shortcut"
            >
              <span class="qsl-overview-shortcut-icon" aria-hidden="true">
                <IconShieldUser class="qsl-h-4 qsl-w-4" />
              </span>
              <span class="qsl-overview-shortcut-title">授权管理</span>
              <IconArrowRight class="qsl-overview-shortcut-arrow" aria-hidden="true" />
            </RouterLink>
            <RouterLink
              v-if="data.canManageSiteGovernance"
              :to="{ name: 'QslBackup' }"
              class="qsl-overview-shortcut"
            >
              <span class="qsl-overview-shortcut-icon" aria-hidden="true">
                <IconDatabase2Line class="qsl-h-4 qsl-w-4" />
              </span>
              <span class="qsl-overview-shortcut-title">备份与恢复</span>
              <IconArrowRight class="qsl-overview-shortcut-arrow" aria-hidden="true" />
            </RouterLink>
          </div>
        </VCard>
        <div class="qsl-flex qsl-justify-end">
          <VButton :disabled="busy" @click="load">刷新概况</VButton>
        </div>
      </template>
    </div>
  </section>
</template>
