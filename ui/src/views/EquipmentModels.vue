<script setup lang="ts">
import HeaderSearchField from '../components/HeaderSearchField.vue'
import PageHeaderContext from '../components/PageHeaderContext.vue'
import ListCardHeader from '../components/ListCardHeader.vue'
import ListFilterBar from '../components/ListFilterBar.vue'
import ListFilterToggle from '../components/ListFilterToggle.vue'
import { IconBookRead, VAlert, VButton, VCard, VEmpty, VPageHeader } from '@halo-dev/components'
import { computed, reactive, ref, watch } from 'vue'
import { useRoute, useRouter, type LocationQueryRaw } from 'vue-router'
import {
  equipmentLabels,
  referenceApi,
  type CatalogEquipmentCategory,
  type EquipmentBrand,
} from '../reference-api'
import { writeFailure } from '../request-failure'
import { createSubmission } from '../submission'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'
import EquipmentFields, { type EquipmentForm } from '../components/EquipmentFields.vue'
import EquipmentBrandPicker from '../components/EquipmentBrandPicker.vue'
import ListPagination from '../components/ListPagination.vue'
import RequestState from '../components/RequestState.vue'
const route = useRoute()
const router = useRouter()
const records = useScopedRequest<Awaited<ReturnType<typeof referenceApi.equipment>>>()
const category = computed<CatalogEquipmentCategory | undefined>(() => {
  const value = route.query.category
  return value === 'RIG' || value === 'ANTENNA' ? value : undefined
})
const appliedQuery = computed(() => (typeof route.query.q === 'string' ? route.query.q : ''))
const query = ref(appliedQuery.value)
const brandFilter = computed(() =>
  typeof route.query.brand === 'string' ? route.query.brand : null,
)
const deleted = computed(() => route.query.deleted === 'true')
const page = computed(() => {
  const value = typeof route.query.page === 'string' ? Number(route.query.page) : 1
  return Number.isInteger(value) && value > 0 && value <= 2147483647 ? value : 1
})
const listQuery = computed(() => ({
  category: category.value,
  q: appliedQuery.value || undefined,
  brand: brandFilter.value ?? undefined,
  deleted: deleted.value ? 'true' : undefined,
  page: page.value === 1 ? undefined : String(page.value),
}))
const selectedBrands = reactive(new Map<string, EquipmentBrand>())
const selectedBrand = computed(() => selectedBrands.get(brandFilter.value ?? ''))
const brandForm = ref<{ name: string; chineseName: string; version: number | null }>()
const brandBaseline = ref('')
const savingBrand = ref(false)
const brandError = ref('')
const creating = ref(false)
const saving = ref(false)
const error = ref('')
const form = ref<EquipmentForm>({
  category: 'RIG',
  brand: null,
  model: '',
  chineseName: '',
  aliases: '',
  source: '',
})
const baseline = ref(JSON.stringify(form.value))
const dirty = computed(
  () =>
    (creating.value && JSON.stringify(form.value) !== baseline.value) ||
    (!!brandForm.value && JSON.stringify(brandForm.value) !== brandBaseline.value),
)
const editing = computed(() => creating.value || !!brandForm.value)
const submission = createSubmission()
useUnsavedForm(
  dirty,
  computed(() => saving.value || savingBrand.value),
)
const load = () =>
  records.run(() =>
    referenceApi.equipment({
      query: appliedQuery.value,
      brand: brandFilter.value ?? undefined,
      category: category.value,
      deleted: deleted.value,
      page: page.value,
      size: 20,
    }),
  )
watch([appliedQuery, category, deleted, page, brandFilter], load, { immediate: true })
watch(appliedQuery, () => (query.value = appliedQuery.value))
watch(category, () => {
  closeModel()
  brandForm.value = undefined
})
function cycleCategory() {
  const next = { RIG: 'ANTENNA', ANTENNA: undefined } as const
  filter({ category: category.value ? next[category.value] : 'RIG' })
}
function filter(changes: LocationQueryRaw) {
  void router.push({ query: { ...listQuery.value, page: undefined, ...changes } })
}
function pickBrand(brand: EquipmentBrand | null) {
  if (brand) selectedBrands.set(brand.name, brand)
}
function editBrand(brand?: EquipmentBrand) {
  brandError.value = ''
  brandForm.value = {
    name: brand?.name ?? '',
    chineseName: brand?.chineseName ?? '',
    version: brand?.version ?? null,
  }
  brandBaseline.value = JSON.stringify(brandForm.value)
}
async function saveBrand() {
  if (!brandForm.value?.name.trim() || savingBrand.value) return
  savingBrand.value = true
  brandError.value = ''
  try {
    const brand = await referenceApi.saveBrand({
      ...brandForm.value,
      chineseName: brandForm.value.chineseName.trim() || null,
    })
    pickBrand(brand)
    brandForm.value = undefined
    savingBrand.value = false
    if (brandFilter.value === brand.name && page.value === 1) void load()
    else filter({ brand: brand.name })
  } catch (cause) {
    brandError.value = writeFailure(cause).message
  } finally {
    savingBrand.value = false
  }
}
function newModel() {
  form.value = {
    category: category.value ?? 'RIG',
    brand: brandFilter.value || null,
    model: '',
    chineseName: '',
    aliases: '',
    source: '',
  }
  baseline.value = JSON.stringify(form.value)
  creating.value = true
}
function closeModel() {
  creating.value = false
  error.value = ''
  submission.reset()
}
function search() {
  const keyword = query.value.trim()
  if (keyword === appliedQuery.value && page.value === 1) void load()
  else filter({ q: keyword || undefined })
}
function clearFilters() {
  query.value = ''
  filter({ category: undefined, q: undefined, brand: undefined, deleted: undefined })
}
async function save() {
  if (saving.value || !form.value.model.trim()) return
  saving.value = true
  error.value = ''
  try {
    const input = {
      ...form.value,
      brand: form.value.brand || null,
      chineseName: form.value.chineseName.trim() || null,
      aliases: form.value.aliases
        .split('\n')
        .map((value) => value.trim())
        .filter(Boolean),
      source: form.value.source || null,
    }
    const result = await referenceApi.createModel({
      ...input,
      requestId: submission.forBody(input),
    })
    closeModel()
    saving.value = false
    await router.push({
      name: 'QslEquipmentModelDetail',
      params: { modelId: result.id },
      query: listQuery.value,
    })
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
      <VAlert v-if="error" :closable="false" type="error" title="保存未完成" :description="error" />
      <VCard v-if="brandForm" :title="brandForm.version === null ? '新建品牌' : '维护品牌'">
        <VAlert
          v-if="brandError"
          :closable="false"
          type="error"
          title="保存品牌未完成"
          :description="brandError"
        />
        <form class="qsl-space-y-3" @submit.prevent="saveBrand">
          <div class="qsl-grid qsl-gap-4 sm:qsl-grid-cols-2">
            <FormKit
              v-model="brandForm.name"
              type="text"
              label="英文品牌"
              required
              :disabled="savingBrand || brandForm.version !== null"
              :delay="0"
            />
            <FormKit
              v-model="brandForm.chineseName"
              type="text"
              label="中文品牌（选填）"
              :disabled="savingBrand"
              :delay="0"
            />
          </div>
          <div class="qsl-flex qsl-gap-2">
            <VButton
              type="secondary"
              :disabled="savingBrand || !brandForm.name.trim()"
              :loading="savingBrand"
              @click="saveBrand"
              >保存品牌</VButton
            >
            <VButton :disabled="savingBrand" @click="brandForm = undefined">取消</VButton>
          </div>
        </form>
      </VCard>
      <VCard v-if="creating && !records.failure.value?.forbidden" title="新建正式型号"
        ><form class="qsl-max-w-3xl qsl-space-y-4" @submit.prevent="save">
          <EquipmentFields v-model="form" :category-locked="!!category" :disabled="saving" />
          <div class="qsl-flex qsl-gap-2">
            <VButton
              type="secondary"
              :disabled="saving || !form.model.trim()"
              :loading="saving"
              @click="save"
              >保存型号</VButton
            >
            <VButton :disabled="saving" @click="closeModel">取消</VButton>
          </div>
        </form></VCard
      >

      <VCard :body-class="['!qsl-p-0']">
        <template #header>
          <ListCardHeader title="设备与天线型号">
            <form class="qsl-list-toolbar" @submit.prevent="search">
              <ListFilterToggle
                :active="!!category"
                :disabled="editing"
                @update:active="cycleCategory"
                >类型：{{ category ? equipmentLabels[category] : '全部' }}</ListFilterToggle
              >
              <ListFilterToggle
                :active="deleted"
                :disabled="editing"
                @update:active="(active) => filter({ deleted: active ? 'true' : undefined })"
                >已删除</ListFilterToggle
              >
              <HeaderSearchField
                v-model="query"
                class="qsl-filter-wide"
                label="型号或别名"
                maxlength="500"
                :disabled="editing"
              />
              <VButton type="secondary" :disabled="editing" @click="search">查询</VButton>
              <VButton :route="{ name: 'QslEquipmentProposals', query: listQuery }"
                >待整理型号</VButton
              >
              <VButton
                v-if="!records.failure.value?.forbidden"
                :disabled="editing"
                @click="editBrand()"
                >新建品牌</VButton
              >
              <VButton
                v-if="!records.failure.value?.forbidden"
                :disabled="editing"
                @click="newModel"
                >新建正式型号</VButton
              >
            </form>
          </ListCardHeader>
        </template>
        <ListFilterBar>
          <EquipmentBrandPicker
            :model-value="brandFilter"
            allow-all
            :selected-label="selectedBrand?.label"
            :disabled="editing"
            @update:model-value="(brand) => filter({ brand: brand ?? undefined })"
            @pick="pickBrand"
          />
          <VButton
            v-if="selectedBrand"
            size="sm"
            :disabled="editing"
            @click="editBrand(selectedBrand)"
            >维护所选品牌</VButton
          >
          <VButton
            v-if="category || appliedQuery || brandFilter !== null || deleted"
            :disabled="editing"
            @click="clearFilters"
            >清空筛选</VButton
          >
        </ListFilterBar>
        <RequestState
          :loading="records.loading.value"
          :failure="records.failure.value"
          @retry="load" />
        <template v-if="records.data.value"
          ><VEmpty
            v-if="!records.data.value.items.length"
            :title="records.data.value.total ? '当前页没有型号' : '没有符合条件的型号'"
            message="可调整搜索和筛选，或独立登记已核对的正式型号。"
          >
            <template v-if="records.data.value.total" #actions>
              <VButton :disabled="editing" @click="filter({})">返回第一页</VButton>
            </template>
          </VEmpty>
          <div v-else class="qsl-table-scroll">
            <table class="qsl-data-table qsl-data-table-compact">
              <thead>
                <tr>
                  <th scope="col" class="qsl-whitespace-nowrap">类型</th>
                  <th scope="col" class="qsl-whitespace-nowrap">品牌中文</th>
                  <th scope="col" class="qsl-whitespace-nowrap">品牌英文</th>
                  <th scope="col">型号</th>
                  <th scope="col" class="qsl-whitespace-nowrap">状态</th>
                  <th scope="col">操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="item in records.data.value.items" :key="item.id">
                  <td class="qsl-whitespace-nowrap">
                    {{ equipmentLabels[item.category] }}
                  </td>
                  <td class="qsl-break-words">{{ item.chineseBrand ?? '—' }}</td>
                  <td class="qsl-break-words">{{ item.brand ?? '—' }}</td>
                  <td class="qsl-break-words qsl-min-w-32">
                    <strong>{{ item.model }}</strong>
                    <p v-if="item.chineseName">{{ item.chineseName }}</p>
                  </td>
                  <td class="qsl-whitespace-nowrap">
                    {{ item.deleted ? '已删除' : '正常' }}
                    <p v-if="item.auditPending" class="qsl-text-xs qsl-text-amber-700">
                      审计待补记
                    </p>
                  </td>
                  <td>
                    <VButton
                      size="xs"
                      class="qsl-whitespace-nowrap"
                      :route="{
                        name: 'QslEquipmentModelDetail',
                        params: { modelId: item.id },
                        query: listQuery,
                      }"
                      >查看与维护</VButton
                    >
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </template>
        <template v-if="records.data.value" #footer
          ><ListPagination
            :page="page"
            :size="records.data.value.size"
            :total="records.data.value.total"
            :disabled="editing"
            @change="(value) => filter({ page: value === 1 ? undefined : value })" /></template
      ></VCard>
    </div>
  </section>
</template>
