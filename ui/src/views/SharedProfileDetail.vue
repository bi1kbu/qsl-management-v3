<script setup lang="ts">
import { Dialog, IconBookRead, VAlert, VButton, VCard, VPageHeader } from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { referenceApi } from '../reference-api'
import { receivingMethods } from '../self-profile-api'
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
  if (!item || detail.busy.value || item.auditPending || (!item.deleted && !item.canDelete)) return
  Dialog.warning({
    title: item.deleted ? '恢复呼号档案？' : '软删除呼号档案？',
    description: `${item.subject}：${item.deleted ? '恢复后重新进入正常共享档案。已单独删除的候选和地址仍须人工恢复；已解除的认领不会自动恢复，须重新申请。' : `该档案将从常用列表和候选中隐藏。已有通联、卡片和寄送记录保留原内容。${item.claimed ? '同时解除该呼号的认领绑定；若这是该账号最后一项有效认领，将永久撤销其全部未用邀请码。' : ''}`}`,
    confirmText: item.deleted ? '恢复档案' : '软删除',
    confirmType: item.deleted ? 'primary' : 'danger',
    cancelText: '取消',
    showCancel: true,
    onConfirm: () => {
      if (
        detail.data.value !== item ||
        detail.busy.value ||
        item.auditPending ||
        (!item.deleted && !item.canDelete)
      )
        return
      return detail.perform(() => referenceApi.profileState(item.id, item.version, !item.deleted))
    },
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
        <VAlert
          v-if="detail.data.value.deleted && detail.data.value.auditPending"
          :closable="false"
          type="warning"
          title="软删除办理未完成"
          description="请由有权管理员继续原操作，完成必要的认领解绑、未用邀请码撤销和审计。恢复档案不会恢复已解除的认领。"
        >
          <template v-if="detail.data.value.canRetryAudit" #actions
            ><VButton
              :disabled="detail.busy.value"
              :loading="detail.busy.value"
              @click="detail.perform(() => referenceApi.retryProfileAudit(id))"
              >继续软删除办理</VButton
            ></template
          >
        </VAlert>
        <AuditPendingNotice
          :pending="detail.data.value.auditPending && !detail.data.value.deleted"
          :retrying="detail.busy.value"
          :can-retry="detail.data.value.canRetryAudit && !detail.busy.value"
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
          <div class="qsl-mb-3 qsl-space-y-1 qsl-text-sm">
            <p v-if="detail.data.value.phone">联系电话：{{ detail.data.value.phone }}</p>
            <p>
              接收方式：{{
                detail.data.value.receivingMethod
                  ? receivingMethods[detail.data.value.receivingMethod]
                  : '未选择'
              }}
              <RouterLink
                v-if="detail.data.value.receivingBureauId"
                class="qsl-underline"
                :to="{
                  name: 'QslBureauDetail',
                  params: { bureauId: detail.data.value.receivingBureauId },
                }"
                >查看卡片局</RouterLink
              >
            </p>
          </div>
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
            v-if="detail.data.value.deleted || detail.data.value.canDelete"
            :type="detail.data.value.deleted ? 'default' : 'danger'"
            class="qsl-mt-4"
            :disabled="detail.busy.value || detail.data.value.auditPending || dirty"
            @click="state"
            >{{ detail.data.value.deleted ? '人工恢复档案' : '软删除档案' }}</VButton
          >
          <p v-if="detail.data.value.claimed" class="qsl-mt-3 qsl-text-xs qsl-text-gray-500">
            已认领档案仅可由超级管理员软删除，并同时解除认领绑定。
          </p>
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
