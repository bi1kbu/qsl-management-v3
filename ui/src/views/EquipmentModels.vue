<script setup lang="ts">
import PageHeaderContext from '../components/PageHeaderContext.vue'
import ListCardHeader from '../components/ListCardHeader.vue'
import { IconBookRead, VAlert, VButton, VCard, VEmpty, VPageHeader } from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { equipmentLabels, referenceApi } from '../reference-api'
import { writeFailure } from '../request-failure'
import { createSubmission } from '../submission'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'
import EquipmentFields, { type EquipmentForm } from '../components/EquipmentFields.vue'
import ListPagination from '../components/ListPagination.vue'
import RequestState from '../components/RequestState.vue'
const router = useRouter()
const records = useScopedRequest<Awaited<ReturnType<typeof referenceApi.equipment>>>()
const query = ref('')
const appliedQuery = ref('')
const category = ref('')
const deleted = ref(false)
const page = ref(1)
const creating = ref(false)
const saving = ref(false)
const error = ref('')
const form = ref<EquipmentForm>({
  category: 'RIG',
  brand: '',
  model: '',
  aliases: '',
  ratedPower: '',
  source: '',
})
const baseline = JSON.stringify(form.value)
const dirty = computed(() => creating.value && JSON.stringify(form.value) !== baseline)
const submission = createSubmission()
useUnsavedForm(dirty, saving)
const load = () =>
  records.run(() =>
    referenceApi.equipment({
      query: appliedQuery.value,
      category: category.value,
      deleted: deleted.value,
      page: page.value,
      size: 20,
    }),
  )
watch([appliedQuery, category, deleted, page], load, { immediate: true })
function search() {
  page.value = 1
  appliedQuery.value = query.value
  void load()
}
async function save() {
  if (saving.value || !form.value.model.trim()) return
  saving.value = true
  error.value = ''
  try {
    const input = {
      ...form.value,
      brand: form.value.brand || null,
      aliases: form.value.aliases
        .split('\n')
        .map((value) => value.trim())
        .filter(Boolean),
      ratedPower: form.value.ratedPower || null,
      source: form.value.source || null,
    }
    const result = await referenceApi.createModel({
      ...input,
      requestId: submission.forBody(input),
    })
    creating.value = false
    submission.reset()
    saving.value = false
    await router.push({ name: 'QslEquipmentModelDetail', params: { modelId: result.id } })
  } catch (cause) {
    const failure = writeFailure(cause)
    error.value = failure.message
    if (failure.forbidden) {
      records.clear()
      records.failure.value = failure
    }
  } finally {
    saving.value = false
  }
}
</script>
<template>
  <section class="qsl-min-w-0">
    <VPageHeader title="电台设备库">
      <template #icon><IconBookRead /></template>
      <template #actions><PageHeaderContext scope="公共资料" /></template>
    </VPageHeader>
    <div class="qsl-space-y-4 qsl-p-4">
      <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
        <VButton type="secondary">正式型号</VButton
        ><VButton :route="{ name: 'QslEquipmentProposals' }">待整理型号</VButton>
      </div>

      <VAlert v-if="error" :closable="false" type="error" title="保存未完成" :description="error" />
      <VCard v-if="creating && !records.failure.value?.forbidden" title="新建正式型号"
        ><form class="qsl-max-w-3xl qsl-space-y-4" @submit.prevent="save">
          <EquipmentFields v-model="form" :disabled="saving" /><VButton
            type="secondary"
            :disabled="saving || !form.model.trim()"
            :loading="saving"
            @click="save"
            >保存型号</VButton
          >
        </form></VCard
      >

      <VCard :body-class="['!qsl-p-0']">
        <template #header>
          <ListCardHeader title="正式型号"
            ><form class="qsl-list-toolbar" @submit.prevent="search">
              <FormKit
                outer-class="qsl-filter-wide"
                v-model="query"
                type="search"
                label="品牌、型号或别名"
                :delay="0"
              /><FormKit
                v-model="category"
                type="select"
                label="类别"
                :options="{ '': '全部类别', ...equipmentLabels }"
                :delay="0"
                @input="page = 1"
              /><VButton type="secondary" @click="search">查询</VButton
              ><label class="qsl-flex qsl-items-center qsl-gap-2 qsl-text-sm"
                ><input v-model="deleted" type="checkbox" @change="page = 1" />已软删除</label
              ><VButton
                v-if="!records.failure.value?.forbidden"
                :disabled="saving"
                @click="creating = true"
                >新建正式型号</VButton
              >
            </form></ListCardHeader
          >
        </template>
        <RequestState
          :loading="records.loading.value"
          :failure="records.failure.value"
          @retry="load" />
        <template v-if="records.data.value"
          ><VEmpty
            v-if="!records.data.value.items.length"
            title="没有符合条件的型号"
            message="可调整搜索和筛选，或独立登记已核对的正式型号。"
          />
          <ul v-else class="qsl-divide-y qsl-divide-gray-100">
            <li
              v-for="item in records.data.value.items"
              :key="item.id"
              class="qsl-flex qsl-flex-wrap qsl-items-center qsl-justify-between qsl-gap-3 qsl-p-4"
            >
              <div>
                <p class="qsl-break-words qsl-text-sm">
                  {{ equipmentLabels[item.category] }} · {{ item.brand }} {{ item.model }}
                </p>
                <p class="qsl-mt-1 qsl-text-xs qsl-text-gray-500">
                  {{ item.deleted ? '已软删除' : '正常'
                  }}{{ item.auditPending ? ' · 审计待补记' : '' }}
                </p>
              </div>
              <VButton
                size="sm"
                :route="{ name: 'QslEquipmentModelDetail', params: { modelId: item.id } }"
                >查看与维护</VButton
              >
            </li>
          </ul>
        </template>
        <template v-if="records.data.value" #footer
          ><ListPagination
            :page="page"
            :size="records.data.value.size"
            :total="records.data.value.total"
            @change="(value) => (page = value)" /></template
      ></VCard>
    </div>
  </section>
</template>
