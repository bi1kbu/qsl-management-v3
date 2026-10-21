<script setup lang="ts">
import {
  Dialog,
  Toast,
  VAlert,
  VButton,
  VCard,
  VEmpty,
  VEntity,
  VEntityContainer,
  VEntityField,
} from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import { writeFailure, type CallsignInstance, type RequestFailure } from '../api'
import { grantApi, type GrantLevels, type GrantView } from '../grant-api'
import { createSubmission } from '../submission'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'
import { displayInstant, displayTimeText } from '../time-display'
import { useTimeDisplay } from '../use-time-display'
import ListPagination from './ListPagination.vue'
import RequestState from './RequestState.vue'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const canRead = computed(
  () => props.instance.permissions.manageGrants || props.instance.permissions.readAudit,
)
const canRecoverAudit = computed(() => canRead.value && props.instance.permissions.p01AuditRecovery)
const page = ref(1)
const records = useScopedRequest<Awaited<ReturnType<typeof grantApi.list>>>()
const editing = ref<GrantView>()
const creating = ref(false)
const target = ref('')
const levels = ref<GrantLevels>({ p01: 'READ', p02: 'READ', p03: 'READ' })
const active = ref(true)
const saving = ref(false)
const error = ref('')
const needsReload = ref(false)
const submission = createSubmission()
const { timeZone } = useTimeDisplay()
const baseline = ref('')
const snapshot = () =>
  JSON.stringify({ target: target.value, ...levels.value, active: active.value })
const dirty = computed(() => (creating.value || !!editing.value) && snapshot() !== baseline.value)
useUnsavedForm(dirty, saving)
const nodes = [
  { key: 'p01', label: 'P01 基本资料' },
  { key: 'p02', label: 'P02 通联业务' },
  { key: 'p03', label: 'P03 卡片业务' },
] as const
const options = [
  { label: '只读', value: 'READ' },
  { label: '操作', value: 'OPERATE' },
  { label: '管理（操作及软删除）', value: 'MANAGE' },
]
const labels = { READ: '只读', OPERATE: '操作', MANAGE: '管理' }
async function load() {
  if (!canRead.value) {
    records.clear()
    return
  }
  editing.value = undefined
  creating.value = false
  needsReload.value = false
  await records.run(() => grantApi.list(props.instance.callsignId, page.value))
}
watch(
  () => [
    props.instance.callsignId,
    canRead.value,
    props.instance.permissions.manageGrants,
    page.value,
  ],
  load,
  { immediate: true },
)
watch(records.failure, (failure) => {
  if (failure?.forbidden) emit('access-denied', failure)
})
function edit(grant?: GrantView) {
  if (!props.instance.permissions.manageGrants) return
  editing.value = grant
  creating.value = !grant
  target.value = grant?.username ?? ''
  levels.value = { p01: grant?.p01 ?? 'READ', p02: grant?.p02 ?? 'READ', p03: grant?.p03 ?? 'READ' }
  active.value = true
  baseline.value = snapshot()
  error.value = ''
  needsReload.value = false
}
function cancelEdit() {
  creating.value = false
  editing.value = undefined
}
async function perform(action: () => Promise<GrantView>) {
  if (!props.instance.permissions.manageGrants) return
  return persist(action)
}
async function retryAudit(grant: GrantView) {
  if (!canRecoverAudit.value) return
  return persist(() => grantApi.retryAudit(props.instance.callsignId, grant.grantId))
}
async function persist(action: () => Promise<GrantView>) {
  if (saving.value || needsReload.value) return
  saving.value = true
  error.value = ''
  try {
    await action()
    submission.reset()
    await load()
    Toast.success('操作已完成，请核对当前授权与审计状态。')
  } catch (cause) {
    const failure = writeFailure(cause)
    error.value = failure.message
    needsReload.value = true
    if (failure.forbidden) {
      records.clear()
      emit('access-denied', failure)
    }
  } finally {
    saving.value = false
  }
}
async function save() {
  const grant = editing.value
  if (grant)
    return perform(() =>
      grantApi.update(props.instance.callsignId, grant.grantId, {
        ...levels.value,
        active: active.value,
        version: grant.version,
      }),
    )
  if (!target.value) return
  const input = { username: target.value, ...levels.value }
  return perform(() =>
    grantApi.create(props.instance.callsignId, { ...input, requestId: submission.forBody(input) }),
  )
}
function revoke(grant: GrantView) {
  if (!props.instance.permissions.manageGrants) return
  Dialog.warning({
    title: `撤销 ${grant.displayName || grant.username} 的共享授权？`,
    description: `账号 ${grant.username} 将失去此授权提供的实例访问能力，已有业务记录继续保留。`,
    confirmText: '撤销授权',
    cancelText: '取消',
    showCancel: true,
    onConfirm: () => perform(() => grantApi.revoke(props.instance.callsignId, grant)),
  })
}
</script>

<template>
  <VAlert
    v-if="!canRead"
    :closable="false"
    type="warning"
    title="无权查看共享授权"
    description="共享授权仅由本实例所有者或超管查看和维护。"
  />
  <div v-else class="qsl-space-y-4">
    <VAlert v-if="error" :closable="false" type="error" title="请核对授权结果" :description="error"
      ><template #actions
        ><VButton :disabled="saving" @click="load">重新读取并核对</VButton></template
      ></VAlert
    >
    <VCard :title="`${instance.callsign} · 共享授权`" :body-class="['!qsl-p-0']">
      <template v-if="instance.permissions.manageGrants" #actions
        ><VButton
          :disabled="saving || records.loading.value || !!editing || creating"
          @click="edit()"
          >添加授权</VButton
        ></template
      >
      <p class="qsl-p-4 qsl-text-sm qsl-text-gray-500">
        只读共享可查询全部实例业务；审计、授权管理、已软删除卡片及确认链接另按当前能力开放。管理包含该节点操作与允许的软删除。
      </p>
      <RequestState
        :loading="records.loading.value"
        :failure="records.failure.value"
        @retry="load"
      />
      <template v-if="records.data.value">
        <VEmpty
          v-if="!records.data.value.items.length"
          title="暂无共享授权"
          message="为符合条件的账号授予此实例的业务权限。"
        />
        <VEntityContainer v-else
          ><VEntity v-for="grant in records.data.value.items" :key="grant.grantId">
            <template #start
              ><VEntityField
                ><template #title
                  >{{ grant.displayName || grant.username }} · {{ grant.username }}</template
                ><template #description
                  ><div class="qsl-space-y-1 qsl-text-xs qsl-text-gray-500">
                    <p>
                      {{ grant.effective ? '生效中' : '未生效' }} ·
                      {{ grant.active ? '已启用' : '已撤销'
                      }}<span v-if="grant.inactiveReason"> · {{ grant.inactiveReason }}</span>
                    </p>
                    <p>
                      P01 {{ labels[grant.p01] }} · P02 {{ labels[grant.p02] }} · P03
                      {{ labels[grant.p03] }}
                    </p>
                    <p>
                      更新：{{ grant.updatedBy }} ·
                      {{ displayTimeText(displayInstant(grant.updatedAt, timeZone)) }}
                    </p>
                    <p v-if="grant.auditPending">审计待补记，请补记后继续变更。</p>
                  </div></template
                ></VEntityField
              ></template
            >
            <template #end
              ><VButton
                v-if="grant.auditPending && canRecoverAudit"
                :disabled="saving || needsReload"
                @click="retryAudit(grant)"
                >补记审计</VButton
              ><template v-else-if="!grant.auditPending && instance.permissions.manageGrants"
                ><VButton
                  :disabled="saving || !!editing || creating || needsReload"
                  @click="edit(grant)"
                  >{{ grant.active && grant.effective ? '修改授权' : '重新授权' }}</VButton
                ><VButton
                  v-if="grant.active"
                  :disabled="saving || !!editing || creating || needsReload"
                  @click="revoke(grant)"
                  >撤销</VButton
                ></template
              ></template
            >
          </VEntity></VEntityContainer
        >
      </template>
      <template v-if="records.data.value" #footer
        ><ListPagination
          :page="page"
          :size="records.data.value.size"
          :total="records.data.value.total"
          :disabled="saving || creating || !!editing"
          @change="page = $event"
      /></template>
    </VCard>
    <VCard
      v-if="instance.permissions.manageGrants && (creating || editing)"
      :title="editing ? `修改 ${editing.username} 的授权` : '添加共享授权'"
    >
      <form @submit.prevent="save">
        <slot
          v-if="creating"
          name="target"
          :target="target"
          :select="(username: string) => (target = username)"
          :disabled="saving || needsReload"
        />
        <p v-else class="qsl-mb-4 qsl-text-sm">账号：{{ editing?.username }}</p>
        <FormKit
          v-for="node in nodes"
          :key="node.key"
          v-model="levels[node.key]"
          type="select"
          :label="node.label"
          :options="options"
          :disabled="saving || needsReload"
        />
        <FormKit
          v-if="editing && !editing.active"
          v-model="active"
          type="checkbox"
          label="重新启用此授权"
          :disabled="saving || needsReload"
        />
        <div class="qsl-flex qsl-gap-2">
          <VButton
            type="secondary"
            :loading="saving"
            :disabled="
              saving ||
              needsReload ||
              (creating && !target) ||
              (!dirty && (!editing || editing.effective))
            "
            @click="save"
            >保存授权</VButton
          ><VButton :disabled="saving" @click="cancelEdit">取消</VButton>
        </div>
      </form>
    </VCard>
  </div>
</template>
