<script setup lang="ts">
import HeaderSearchField from '../components/HeaderSearchField.vue'
import PageHeaderContext from '../components/PageHeaderContext.vue'
import ListCardHeader from '../components/ListCardHeader.vue'
import ListFilterToggle from '../components/ListFilterToggle.vue'
import { IconBookRead, VButton, VCard, VEmpty, VPageHeader, VTabbar } from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import { bureauApi } from '../bureau-api'
import { useScopedRequest } from '../use-scoped-request'
import ListPagination from '../components/ListPagination.vue'
import RequestState from '../components/RequestState.vue'
import BureauProposals from '../components/BureauProposals.vue'

const enabledOptions = [
  { label: '全部', enabled: undefined },
  { label: '启用', enabled: true },
  { label: '停用', enabled: false },
]

const records = useScopedRequest<Awaited<ReturnType<typeof bureauApi.list>>>()
const query = ref('')
const appliedQuery = ref('')
const enabledIndex = ref(0)
const enabledFilter = computed(() => enabledOptions[enabledIndex.value])
const deleted = ref(false)
const page = ref(1)
const tab = ref('directory')
const canManage = computed(() => records.data.value?.canManage === true)
const proposals = ref<InstanceType<typeof BureauProposals>>()
async function changeTab(value: string | number) {
  if (value !== 'directory' && value !== 'proposals') return
  if (value === tab.value || (value === 'proposals' && !canManage.value)) return
  if (tab.value === 'proposals' && proposals.value && !(await proposals.value.close())) return
  tab.value = value
}
watch(canManage, (value) => {
  if (!value) tab.value = 'directory'
})
const load = () =>
  records.run(() =>
    bureauApi.list({
      query: appliedQuery.value,
      enabled: enabledFilter.value.enabled,
      deleted: deleted.value,
      page: page.value,
      size: 20,
    }),
  )
watch([appliedQuery, enabledFilter, deleted, page], load, { immediate: true })
function cycleEnabledFilter() {
  enabledIndex.value = (enabledIndex.value + 1) % enabledOptions.length
  page.value = 1
}
function search() {
  page.value = 1
  appliedQuery.value = query.value
  void load()
}
</script>

<template>
  <section class="qsl-min-w-0">
    <VPageHeader title="卡片局名录">
      <template #icon><IconBookRead /></template>
      <template #actions><PageHeaderContext scope="公共资料" /></template>
    </VPageHeader>
    <div class="qsl-space-y-4 qsl-p-4">
      <VTabbar
        v-if="canManage"
        :active-id="tab"
        :items="[
          { id: 'directory', label: '正式卡片局' },
          { id: 'proposals', label: '待审批' },
        ]"
        @change="changeTab"
      />
      <BureauProposals v-if="canManage && tab === 'proposals'" ref="proposals" />
      <VCard v-show="tab === 'directory'" :body-class="['!qsl-p-0']">
        <template #header>
          <ListCardHeader title="正式卡片局">
            <form class="qsl-list-toolbar" @submit.prevent="search">
              <ListFilterToggle
                :active="enabledFilter.enabled !== undefined"
                @update:active="cycleEnabledFilter"
                >启用状态：{{ enabledFilter.label }}</ListFilterToggle
              >
              <ListFilterToggle v-model:active="deleted" @update:active="page = 1"
                >已删除</ListFilterToggle
              >
              <HeaderSearchField
                class="qsl-filter-wide"
                v-model="query"
                label="名称、国家/地区或服务范围"
              />
              <VButton type="secondary" @click="search">查询</VButton>
              <VButton v-if="records.data.value?.canManage" :route="{ name: 'QslBureauCreate' }"
                >新建卡片局</VButton
              >
            </form>
          </ListCardHeader>
        </template>
        <RequestState
          :loading="records.loading.value"
          :failure="records.failure.value"
          @retry="load"
        />
        <template v-if="records.data.value">
          <VEmpty
            v-if="!records.data.value.items.length"
            title="没有符合条件的卡片局"
            message="可调整搜索、启用状态或删除筛选。"
          />
          <ul v-else class="qsl-divide-y qsl-divide-gray-100">
            <li v-for="item in records.data.value.items" :key="item.id" class="qsl-list-row">
              <div class="qsl-min-w-0">
                <strong class="qsl-break-words qsl-text-sm">{{ item.name }}</strong>
                <p class="qsl-mt-1 qsl-break-words qsl-text-xs qsl-text-gray-500">
                  {{ item.country || '国家/地区未记录' }} · {{ item.enabled ? '启用' : '停用'
                  }}{{ item.deleted ? ' · 已删除' : ''
                  }}{{ item.auditPending ? ' · 审计待补记' : '' }}
                </p>
                <p
                  v-if="item.serviceArea"
                  class="qsl-mt-1 qsl-break-words qsl-text-xs qsl-text-gray-500"
                >
                  服务范围：{{ item.serviceArea }}
                </p>
              </div>
              <VButton
                size="sm"
                :route="{ name: 'QslBureauDetail', params: { bureauId: item.id } }"
                >{{ records.data.value.canManage ? '查看与维护' : '查看详情' }}</VButton
              >
            </li>
          </ul>
        </template>
        <template v-if="records.data.value" #footer
          ><ListPagination
            :page="page"
            :size="records.data.value.size"
            :total="records.data.value.total"
            @change="(value) => (page = value)"
        /></template>
      </VCard>
    </div>
  </section>
</template>
