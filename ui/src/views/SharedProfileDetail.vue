<script setup lang="ts">
import { Dialog, IconBookRead, VAlert, VButton, VCard, VPageHeader } from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { referenceApi } from '../reference-api'
import { useReferenceDetail } from '../use-reference-detail'
import { useUnsavedForm } from '../use-unsaved-form'
import AuditPendingNotice from '../components/AuditPendingNotice.vue'
import RequestState from '../components/RequestState.vue'
import ReferenceCandidates from '../components/ReferenceCandidates.vue'
import ReferenceAddresses from '../components/ReferenceAddresses.vue'
import PageHeaderContext from '../components/PageHeaderContext.vue'
import { useTimeDisplay } from '../use-time-display'
import { displayInstant, displayTimeText } from '../time-display'

const route = useRoute()
const id = computed(() => String(route.params.profileId))
const detail = useReferenceDetail(() => referenceApi.profile(id.value))
const form = ref({ note: '', email: '' })
const original = ref(JSON.stringify(form.value))
const dirty = computed(
  () => JSON.stringify(form.value) !== original.value && Boolean(detail.data.value),
)
const { timeZone } = useTimeDisplay()
useUnsavedForm(dirty, detail.busy)
async function load() {
  const result = await detail.load()
  if (result && !dirty.value) resetForm()
}
function resetForm() {
  form.value = { note: detail.data.value?.note || '', email: detail.data.value?.email || '' }
  original.value = JSON.stringify(form.value)
}
watch(
  id,
  async () => {
    detail.clear()
    original.value = JSON.stringify(form.value)
    await detail.load()
    resetForm()
  },
  { immediate: true },
)
async function save() {
  const item = detail.data.value
  if (!item || item.deleted || item.auditPending) return
  if (
    await detail.perform(() =>
      referenceApi.updateProfile(item.id, { ...form.value, version: item.version }),
    )
  )
    resetForm()
}
function state() {
  const item = detail.data.value
  if (!item) return
  Dialog.warning({
    title: item.deleted ? '恢复呼号档案？' : '软删除呼号档案？',
    description: `${item.subject}：${item.deleted ? '恢复后重新进入正常共享档案。已单独删除的候选和地址仍须人工恢复。' : '退出正常档案及候选查询；保留原ID和资料，不修改历史QSO、卡片和寄送快照。'}`,
    confirmText: item.deleted ? '恢复档案' : '软删除',
    confirmType: item.deleted ? 'primary' : 'danger',
    cancelText: '取消',
    showCancel: true,
    onConfirm: () =>
      detail.perform(() => referenceApi.profileState(item.id, item.version, !item.deleted)),
  })
}
</script>
<template>
  <section class="qsl-min-w-0">
    <VPageHeader title="呼号档案详情">
      <template #icon><IconBookRead /></template>
      <template #actions><PageHeaderContext scope="公共资料" /></template>
    </VPageHeader>
    <div class="qsl-space-y-4 qsl-p-4">
      <RequestState :loading="detail.loading.value" :failure="detail.failure.value" @retry="load" />
      <VAlert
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
      <template v-if="detail.data.value">
        <AuditPendingNotice
          :pending="detail.data.value.auditPending"
          :retrying="detail.busy.value"
          :can-retry="!detail.busy.value"
          @retry="detail.perform(() => referenceApi.retryProfileAudit(id))"
        />
        <VCard :title="detail.data.value.subject">
          <p class="qsl-mb-3 qsl-text-xs qsl-text-gray-500">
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
          <form class="qsl-max-w-3xl qsl-space-y-4" @submit.prevent="save">
            <fieldset
              :disabled="
                detail.busy.value || detail.data.value.auditPending || detail.data.value.deleted
              "
              class="qsl-space-y-4"
            >
              <FormKit v-model="form.email" type="email" label="联系邮箱" :delay="0" /><FormKit
                v-model="form.note"
                type="textarea"
                label="共享说明"
                :delay="0"
              />
              <VButton
                type="secondary"
                :disabled="!dirty"
                :loading="detail.busy.value"
                @click="save"
                >保存基本资料</VButton
              >
            </fieldset>
          </form>
          <VButton
            :type="detail.data.value.deleted ? 'default' : 'danger'"
            class="qsl-mt-4"
            :disabled="detail.busy.value || detail.data.value.auditPending || dirty"
            @click="state"
            >{{ detail.data.value.deleted ? '人工恢复档案' : '软删除档案' }}</VButton
          >
        </VCard>
        <ReferenceCandidates
          :profile="detail.data.value"
          :busy="detail.busy.value || dirty"
          :perform="detail.perform"
        />
        <ReferenceAddresses
          :profile="detail.data.value"
          :busy="detail.busy.value || dirty"
          :perform="detail.perform"
        />
      </template>
      <VButton :disabled="detail.busy.value" :route="{ name: 'QslSharedProfiles' }"
        >返回呼号档案</VButton
      >
    </div>
  </section>
</template>
