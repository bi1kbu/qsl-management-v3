<script setup lang="ts">
import { VAlert, VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import type { CallsignInstance, RequestFailure } from '../api'
import { eqslTemplateApi, type EqslTemplatePage } from '../eqsl-template-api'
import HeaderSearchField from '../components/HeaderSearchField.vue'
import ListCardHeader from '../components/ListCardHeader.vue'
import ListPagination from '../components/ListPagination.vue'
import ImagePreview from '../components/ImagePreview.vue'
import RequestState from '../components/RequestState.vue'
import { useScopedRequest } from '../use-scoped-request'
import { displayInstant, displayTimeText } from '../time-display'
import { useTimeDisplay } from '../use-time-display'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const records = useScopedRequest<EqslTemplatePage>()
const query = ref('')
const appliedQuery = ref('')
const page = ref(1)
const { timeZone } = useTimeDisplay()
const canRead = computed(
  () =>
    props.instance.permissions.p03Operate ||
    props.instance.permissions.p03Manage ||
    props.instance.permissions.canContinueCards ||
    props.instance.permissions.canManageExistingCards,
)
const canManage = computed(() => props.instance.permissions.p03Manage && !props.instance.blocked)
const load = () =>
  canRead.value
    ? records.run(() =>
        eqslTemplateApi.list(props.instance.callsignId, {
          page: page.value,
          size: 20,
          keyword: appliedQuery.value,
        }),
      )
    : records.clear()
watch([page, () => props.instance.callsignId, canRead], load, { immediate: true })
watch(records.failure, (failure) => {
  if (failure?.forbidden) emit('access-denied', failure)
})
function search() {
  appliedQuery.value = query.value
  if (page.value !== 1) page.value = 1
  else void load()
}
</script>

<template>
  <VCard :body-class="['!qsl-p-0']">
    <template #header
      ><ListCardHeader title="电子卡模板">
        <form v-if="canRead" class="qsl-list-toolbar" @submit.prevent="search">
          <HeaderSearchField v-model="query" label="模板名称搜索" placeholder="搜索模板名称" />
          <VButton @click="search">查询</VButton>
          <VButton
            v-if="canManage"
            type="secondary"
            :route="{ name: 'QslEqslTemplateCreate', query: { callsignId: instance.callsignId } }"
            >新建模板</VButton
          >
        </form>
      </ListCardHeader></template
    >
    <VAlert
      v-if="!canRead"
      :closable="false"
      type="info"
      title="当前无模板使用权限"
      description="请联系呼号管理员授予卡片业务操作权限。"
    />
    <RequestState :loading="records.loading.value" :failure="records.failure.value" @retry="load" />
    <template v-if="records.data.value">
      <VEmpty
        v-if="!records.data.value.items.length"
        title="没有符合条件的电子卡模板"
        :message="
          appliedQuery
            ? '可调整搜索内容。'
            : canManage
              ? '新建模板，选择底图并添加文字。'
              : '请由卡片业务管理人员建立模板。'
        "
      />
      <ul v-else class="qsl-divide-y qsl-divide-gray-100">
        <li v-for="item in records.data.value.items" :key="item.id" class="qsl-list-row">
          <ImagePreview :image="item.image" :alt="item.name" class="qsl-w-36 qsl-shrink-0" />
          <div class="qsl-min-w-0 qsl-flex-1">
            <strong class="qsl-break-words qsl-text-sm">{{ item.name }}</strong>
            <p class="qsl-mt-1 qsl-text-xs qsl-text-gray-600">
              {{ item.layout.width }} × {{ item.layout.height }} px ·
              {{ item.layout.elements.length }} 个文本框 · {{ item.enabled ? '可用' : '已停用' }}
            </p>
            <p class="qsl-mt-1 qsl-text-xs qsl-text-gray-500">
              {{ item.updatedBy }} · {{ displayTimeText(displayInstant(item.updatedAt, timeZone)) }}
            </p>
            <p v-if="item.auditPending" class="qsl-mt-1 qsl-text-xs qsl-text-amber-700">
              已保存，审计待补记
            </p>
          </div>
          <VButton
            size="sm"
            :route="{
              name: 'QslEqslTemplateEdit',
              params: { templateId: item.id },
              query: { callsignId: instance.callsignId },
            }"
            >{{ canManage ? '编辑模板' : '查看与预览' }}</VButton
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
</template>
