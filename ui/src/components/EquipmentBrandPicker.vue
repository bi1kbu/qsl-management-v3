<script setup lang="ts">
import { computed, ref } from 'vue'
import { VButton } from '@halo-dev/components'
import { referenceApi, type EquipmentBrand } from '../reference-api'
import { useScopedRequest } from '../use-scoped-request'
import ListPagination from './ListPagination.vue'
import RequestState from './RequestState.vue'

const value = defineModel<string | null>({ required: true })
const props = defineProps<{ disabled?: boolean; allowAll?: boolean; selectedLabel?: string }>()
const emit = defineEmits<{ pick: [brand: EquipmentBrand | null] }>()
const records = useScopedRequest<Awaited<ReturnType<typeof referenceApi.brands>>>()
const open = ref(false)
const query = ref('')
const applied = ref('')
const page = ref(1)
const selected = ref<EquipmentBrand>()
const selectionLabel = computed(
  () =>
    props.selectedLabel ||
    (value.value === ''
      ? '无品牌'
      : selected.value?.name === value.value
        ? selected.value.label
        : value.value || (props.allowAll ? '全部品牌' : '无品牌')),
)
const load = () =>
  records.run(() => referenceApi.brands({ query: applied.value, page: page.value, size: 20 }))

function toggle() {
  open.value = !open.value
  if (open.value) void load()
}
function search() {
  page.value = 1
  applied.value = query.value
  void load()
}
function pageTo(next: number) {
  page.value = next
  void load()
}
function pick(brand: EquipmentBrand | null, unbranded = false) {
  selected.value = brand || undefined
  value.value = brand?.name ?? (props.allowAll && unbranded ? '' : null)
  emit('pick', brand)
  open.value = false
}
</script>

<template>
  <div class="qsl-space-y-2">
    <VButton size="sm" :disabled="disabled" :aria-expanded="open" @click="toggle">
      品牌：{{ selectionLabel }}
    </VButton>
    <div v-if="open" class="qsl-space-y-3">
      <div class="qsl-flex qsl-flex-wrap qsl-items-end qsl-gap-2">
        <FormKit
          v-model="query"
          type="text"
          label="品牌名称"
          :delay="0"
          @keydown.enter.prevent="search"
        />
        <VButton size="sm" :disabled="disabled" @click="search">查询品牌</VButton>
      </div>
      <RequestState
        :loading="records.loading.value"
        :failure="records.failure.value"
        @retry="load"
      />
      <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
        <VButton v-if="allowAll" size="sm" :disabled="disabled" @click="pick(null)"
          >全部品牌</VButton
        >
        <VButton size="sm" :disabled="disabled" @click="pick(null, true)">无品牌</VButton>
        <VButton
          v-for="brand in records.data.value?.items"
          :key="brand.id"
          size="sm"
          :disabled="disabled"
          @click="pick(brand)"
        >
          {{ brand.label }}
        </VButton>
      </div>
      <p
        v-if="records.data.value && !records.data.value.items.length"
        class="qsl-text-xs qsl-text-gray-500"
      >
        没有匹配的品牌。
      </p>
      <ListPagination
        v-if="records.data.value && records.data.value.total > records.data.value.size"
        :page="page"
        :size="records.data.value.size"
        :total="records.data.value.total"
        :disabled="disabled"
        @change="pageTo"
      />
    </div>
  </div>
</template>
