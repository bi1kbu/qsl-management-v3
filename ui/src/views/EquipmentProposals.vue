<script setup lang="ts">
import { IconBookRead, VButton, VCard, VEmpty, VPageHeader } from '@halo-dev/components'
import { ref, watch } from 'vue'
import {
  equipmentLabels,
  referenceApi,
  type EquipmentProposal,
  type ProposalStatus,
} from '../reference-api'
import { useScopedRequest } from '../use-scoped-request'
import EquipmentProposalEditor from '../components/EquipmentProposalEditor.vue'
import ListPagination from '../components/ListPagination.vue'
import RequestState from '../components/RequestState.vue'
const records = useScopedRequest<Awaited<ReturnType<typeof referenceApi.proposals>>>()
const query = ref('')
const appliedQuery = ref('')
const status = ref<ProposalStatus>('PENDING')
const page = ref(1)
const selected = ref<EquipmentProposal>()
const labels = {
  PENDING: '待整理',
  IGNORED: '已忽略',
  LINKED: '已归入正式型号',
  APPROVED: '已采纳为正式型号',
}
const load = () =>
  records.run(() =>
    referenceApi.proposals({
      query: appliedQuery.value,
      status: status.value,
      page: page.value,
      size: 20,
    }),
  )
watch([appliedQuery, status, page], load, { immediate: true })
function search() {
  page.value = 1
  appliedQuery.value = query.value
  void load()
}
function select(item: EquipmentProposal) {
  selected.value = item
}
function closeEditor() {
  selected.value = undefined
  void load()
}
async function readCurrent() {
  const result = await referenceApi.proposals({
    query: appliedQuery.value,
    status: status.value,
    page: page.value,
    size: 20,
  })
  records.data.value = result
  return result.items.find((item) => item.id === selected.value?.id)
}
</script>
<template>
  <section class="qsl-min-w-0">
    <VPageHeader title="待整理型号"
      ><template #icon><IconBookRead /></template
    ></VPageHeader>
    <div class="qsl-space-y-4 qsl-p-4">
      <p class="qsl-text-xs qsl-text-gray-500">
        范围：团队（站点） · QSO未知名称保留待整理，人工采纳不回溯修改旧通联或补入呼号曾用资料。
      </p>
      <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
        <VButton :route="{ name: 'QslEquipmentModels' }">正式型号</VButton
        ><VButton type="secondary">待整理型号</VButton>
      </div>
      <template v-if="!selected"
        ><form class="qsl-flex qsl-flex-wrap qsl-items-end qsl-gap-3" @submit.prevent="search">
          <FormKit v-model="query" type="search" label="名称搜索" :delay="0" /><FormKit
            v-model="status"
            type="select"
            label="整理状态"
            :options="labels"
            :delay="0"
            @input="page = 1"
          /><VButton type="secondary" @click="search">查询</VButton>
        </form>
        <RequestState
          :loading="records.loading.value"
          :failure="records.failure.value"
          @retry="load" />
        <VCard v-if="records.data.value" title="型号候选" :body-class="['!qsl-p-0']"
          ><VEmpty
            v-if="!records.data.value.items.length"
            title="没有此状态的型号候选"
            message="可调整搜索和状态筛选。" />
          <ul v-else class="qsl-divide-y qsl-divide-gray-100">
            <li
              v-for="item in records.data.value.items"
              :key="item.id"
              class="qsl-flex qsl-flex-wrap qsl-items-center qsl-justify-between qsl-gap-3 qsl-p-4"
            >
              <div>
                <p class="qsl-break-words qsl-text-sm">
                  {{ equipmentLabels[item.category] }} · {{ item.name }}
                </p>
                <p class="qsl-mt-1 qsl-text-xs qsl-text-gray-500">
                  {{ labels[item.status] }}{{ item.auditPending ? ' · 审计待补记' : '' }}
                </p>
              </div>
              <VButton size="sm" @click="select(item)">查看与整理</VButton>
            </li>
          </ul>
          <template #footer
            ><ListPagination
              :page="page"
              :size="records.data.value.size"
              :total="records.data.value.total"
              @change="(value) => (page = value)" /></template></VCard
      ></template>
      <EquipmentProposalEditor
        v-else
        :key="selected.id"
        :proposal="selected"
        :read-current="readCurrent"
        @close="closeEditor"
      />
    </div>
  </section>
</template>
