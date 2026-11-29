<script setup lang="ts">
import { Dialog, IconBookRead, VAlert, VButton, VCard, VPageHeader } from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { referenceApi } from '../reference-api'
import { useReferenceDetail } from '../use-reference-detail'
import { useUnsavedForm } from '../use-unsaved-form'
import { useTimeDisplay } from '../use-time-display'
import { displayInstant, displayTimeText } from '../time-display'
import EquipmentFields, { type EquipmentForm } from '../components/EquipmentFields.vue'
import AuditPendingNotice from '../components/AuditPendingNotice.vue'
import RequestState from '../components/RequestState.vue'
import PageHeaderContext from '../components/PageHeaderContext.vue'
const route = useRoute()
const id = computed(() => String(route.params.modelId))
const detail = useReferenceDetail(() => referenceApi.model(id.value))
const historicalFeedline = computed(() => detail.data.value?.category === 'FEEDLINE')
const listQuery = computed(() => ({
  ...route.query,
  category:
    route.query.category ?? (detail.data.value?.category === 'ANTENNA' ? 'ANTENNA' : undefined),
}))
const form = ref<EquipmentForm>({
  category: 'RIG',
  brand: null,
  model: '',
  chineseName: '',
  aliases: '',
  ratedPower: '',
  source: '',
})
const baseline = ref(JSON.stringify(form.value))
const dirty = computed(() => JSON.stringify(form.value) !== baseline.value)
const { timeZone } = useTimeDisplay()
useUnsavedForm(dirty, detail.busy)
function reset() {
  const item = detail.data.value
  if (!item) return
  form.value = {
    category: item.category,
    brand: item.brand,
    model: item.model,
    chineseName: item.chineseName || '',
    aliases: item.aliases.join('\n'),
    ratedPower: item.ratedPower || '',
    source: item.source || '',
  }
  baseline.value = JSON.stringify(form.value)
}
async function load() {
  const preserve = dirty.value
  await detail.load()
  if (!preserve) reset()
}
watch(id, load, { immediate: true })
async function save() {
  const item = detail.data.value
  if (
    !item ||
    historicalFeedline.value ||
    item.auditPending ||
    item.deleted ||
    !form.value.model.trim()
  )
    return
  if (
    await detail.perform(() =>
      referenceApi.updateModel(item.id, {
        ...form.value,
        version: item.version,
        brand: form.value.brand || null,
        chineseName: form.value.chineseName.trim() || null,
        aliases: form.value.aliases
          .split('\n')
          .map((value) => value.trim())
          .filter(Boolean),
        ratedPower: form.value.ratedPower || null,
        source: form.value.source || null,
      }),
    )
  )
    reset()
}
function state() {
  const item = detail.data.value
  if (!item || historicalFeedline.value) return
  Dialog.warning({
    title: item.deleted ? '恢复正式型号？' : '软删除正式型号？',
    description: `${item.displayName}：${item.deleted ? '恢复后重新进入正式型号候选。' : '新记录填写时将不再推荐此型号。既有通联、档案、卡片和寄送资料保留原内容。'}`,
    confirmText: item.deleted ? '恢复型号' : '软删除',
    confirmType: item.deleted ? 'primary' : 'danger',
    cancelText: '取消',
    showCancel: true,
    onConfirm: () =>
      detail.perform(() => referenceApi.modelState(item.id, item.version, !item.deleted)),
  })
}
</script>
<template>
  <section class="qsl-min-w-0">
    <VPageHeader title="正式型号详情">
      <template #icon><IconBookRead /></template>
      <template #actions><PageHeaderContext scope="公共资料" /></template>
    </VPageHeader>
    <div class="qsl-space-y-4 qsl-p-4">
      <RequestState
        :loading="detail.loading.value"
        :failure="detail.failure.value"
        @retry="load"
      /><VAlert
        v-if="detail.error.value"
        :closable="false"
        type="error"
        title="请核对处理结果"
        :description="detail.error.value"
        ><template #actions
          ><VButton :disabled="detail.busy.value" @click="detail.refresh"
            >重新读取并核对</VButton
          ></template
        ></VAlert
      >
      <template v-if="detail.data.value"
        ><AuditPendingNotice
          :pending="detail.data.value.auditPending"
          :retrying="detail.busy.value"
          :can-retry="!detail.busy.value"
          @retry="detail.perform(() => referenceApi.retryModelAudit(id))"
        /><VCard :title="detail.data.value.displayName"
          ><p class="qsl-mb-4 qsl-text-xs qsl-text-gray-500">
            {{ detail.data.value.deleted ? '已软删除' : '正常' }} · 更新人：{{
              detail.data.value.updatedBy || '未记录'
            }}
            ·
            {{
              detail.data.value.updatedAt
                ? displayTimeText(displayInstant(detail.data.value.updatedAt, timeZone))
                : '未记录'
            }}
          </p>
          <p v-if="historicalFeedline" class="qsl-mb-4 qsl-text-sm qsl-text-gray-500">
            历史馈线型号仅供查看。录入通联时可直接填写馈线。
          </p>
          <form class="qsl-max-w-3xl qsl-space-y-4" @submit.prevent="save">
            <EquipmentFields
              v-model="form"
              category-locked
              :disabled="
                historicalFeedline ||
                detail.busy.value ||
                detail.data.value.deleted ||
                detail.data.value.auditPending
              "
            />
            <div v-if="!historicalFeedline" class="qsl-flex qsl-flex-wrap qsl-gap-2">
              <VButton
                type="secondary"
                :disabled="
                  !dirty ||
                  detail.busy.value ||
                  detail.data.value.deleted ||
                  detail.data.value.auditPending
                "
                :loading="detail.busy.value"
                @click="save"
                >保存型号</VButton
              ><VButton
                :type="detail.data.value.deleted ? 'default' : 'danger'"
                :disabled="dirty || detail.busy.value || detail.data.value.auditPending"
                @click="state"
                >{{ detail.data.value.deleted ? '人工恢复型号' : '软删除型号' }}</VButton
              >
            </div>
          </form></VCard
        ></template
      >
      <VButton
        :disabled="detail.busy.value"
        :route="{ name: 'QslEquipmentModels', query: listQuery }"
        >返回电台设备库</VButton
      >
    </div>
  </section>
</template>
