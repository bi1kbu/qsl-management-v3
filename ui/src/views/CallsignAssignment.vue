<script setup lang="ts">
import { Dialog, IconTeam, VAlert, VButton, VCard, VEmpty, VPageHeader } from '@halo-dev/components'
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { requestFailure, writeFailure } from '../api'
import { governanceApi, type InstanceGovernanceView, type OwnerTarget } from '../governance-api'
import RequestState from '../components/RequestState.vue'
import PageHeaderContext from '../components/PageHeaderContext.vue'
import { displayInstant, displayTimeText } from '../time-display'
import { useScopedRequest } from '../use-scoped-request'
import { useTimeDisplay } from '../use-time-display'
import { useUnsavedForm } from '../use-unsaved-form'

const route = useRoute()
const router = useRouter()
const instances = useScopedRequest<Awaited<ReturnType<typeof governanceApi.list>>>()
const current = useScopedRequest<InstanceGovernanceView>()
const id = computed(() =>
  typeof route.query.callsignId === 'string' ? route.query.callsignId : '',
)
const username = ref('')
const target = ref<OwnerTarget>()
const checking = ref(false)
const saving = ref(false)
const error = ref('')
const success = ref('')
const { timeZone } = useTimeDisplay()
const dirty = computed(() => username.value.trim().length > 0)
const sameOwner = computed(
  () =>
    !!target.value &&
    current.data.value?.ownerUsername === target.value.username &&
    current.data.value.ownerAccountCreatedAt === target.value.accountCreatedAt,
)
const busy = computed(() => checking.value || saving.value || current.loading.value)
useUnsavedForm(dirty, saving)
let targetRevision = 0

function resetTarget() {
  targetRevision++
  checking.value = false
  target.value = undefined
}
watch(username, resetTarget)
watch(id, loadCurrent)
onMounted(load)

async function loadCurrent() {
  resetTarget()
  username.value = ''
  error.value = ''
  success.value = ''
  current.clear()
  const selectedId = id.value
  if (selectedId) await current.run(() => governanceApi.get(selectedId))
  if (current.failure.value?.forbidden) deny(current.failure.value)
}

async function refreshCurrent() {
  resetTarget()
  const selectedId = id.value
  if (selectedId) await current.run(() => governanceApi.get(selectedId))
  if (current.failure.value?.forbidden) deny(current.failure.value)
}

async function load() {
  await instances.run(governanceApi.list)
  if (instances.data.value) await loadCurrent()
}

function select(event: Event) {
  const element = event.target as HTMLSelectElement
  void router.push({ query: { callsignId: element.value } }).then(() => {
    element.value = id.value
  })
}

async function checkTarget() {
  if (busy.value || !current.data.value || !username.value.trim()) return
  resetTarget()
  const revision = targetRevision
  const selectedId = id.value
  const checkedUsername = username.value.trim()
  checking.value = true
  error.value = ''
  success.value = ''
  try {
    const result = await governanceApi.ownerTarget(selectedId, checkedUsername)
    if (revision === targetRevision && id.value === selectedId) target.value = result
  } catch (cause) {
    if (revision !== targetRevision || id.value !== selectedId) return
    const failure = requestFailure(cause)
    error.value = failure.message
    if (failure.forbidden) deny(failure)
  } finally {
    if (revision === targetRevision) checking.value = false
  }
}

function deny(failure: ReturnType<typeof writeFailure>) {
  resetTarget()
  current.clear()
  instances.clear()
  instances.failure.value = failure
}

function accept(view: InstanceGovernanceView) {
  current.data.value = view
  if (instances.data.value) {
    instances.data.value = {
      items: instances.data.value.items.map((item) =>
        item.callsignId === view.callsignId ? view : item,
      ),
    }
  }
}

async function write(action: () => Promise<InstanceGovernanceView>, message: string) {
  if (busy.value) return
  const selectedId = id.value
  saving.value = true
  error.value = ''
  success.value = ''
  try {
    const result = await action()
    if (id.value !== selectedId) return
    accept(result)
    username.value = ''
    resetTarget()
    success.value = message
  } catch (cause) {
    if (id.value !== selectedId) return
    const failure = writeFailure(cause)
    error.value = `${failure.message} 请核对下方重新读取的实际状态，再查验账号并确认。`
    resetTarget()
    if (failure.forbidden) {
      deny(failure)
    } else {
      const result = await current.run(() => governanceApi.get(selectedId))
      if (result) accept(result)
      if (current.failure.value?.forbidden) deny(current.failure.value)
    }
  } finally {
    saving.value = false
  }
}

function confirmAssignment() {
  const instance = current.data.value
  const checked = target.value
  if (busy.value || !instance || !checked?.eligible || sameOwner.value || instance.auditPending)
    return
  const selectedId = instance.callsignId
  const version = instance.version
  const revision = targetRevision
  Dialog.warning({
    title:
      instance.ownerBindingRequired && checked.username === instance.ownerUsername
        ? '确认重新绑定同名账号？'
        : '确认替换实例所有者？',
    description: `实例 ${instance.callsign}（${selectedId}）：将当前所有者 ${instance.ownerUsername} 替换为 ${checked.displayName || checked.username}（${checked.username}，账号创建于 ${time(checked.accountCreatedAt)}）。本实例全部共享授权将撤销，由新所有者重新授予；新账号原有及其他实例不受影响。实例 ID、原创建人和全部业务历史保持不变。`,
    confirmText: '确认分配并撤销全部共享',
    confirmType: 'danger',
    cancelText: '取消',
    showCancel: true,
    onConfirm: () => {
      if (
        id.value !== selectedId ||
        current.data.value?.version !== version ||
        targetRevision !== revision
      )
        return
      return write(
        () =>
          governanceApi.assignOwner(selectedId, {
            version,
            username: checked.username,
            accountCreatedAt: checked.accountCreatedAt,
          }),
        '实例所有者已更新，原共享授权已撤销。请由新所有者重新授权。',
      )
    },
  })
}

function retryAudit() {
  const selectedId = id.value
  return write(() => governanceApi.retryAudit(selectedId), '已完成审计补记，请核对当前状态。')
}

function time(value: string) {
  return displayTimeText(displayInstant(value, timeZone.value))
}
</script>

<template>
  <section class="qsl-min-w-0">
    <VPageHeader title="更换所有者">
      <template #icon><IconTeam /></template>
      <template #actions><PageHeaderContext scope="全站" /></template>
    </VPageHeader>
    <div class="qsl-space-y-4 qsl-p-4">
      <VButton :route="{ name: 'QslInstanceManagement' }">返回实例管理</VButton>
      <RequestState
        :loading="instances.loading.value"
        :failure="instances.failure.value"
        @retry="load"
      />
      <template v-if="instances.data.value">
        <VEmpty
          v-if="!instances.data.value.items.length"
          title="尚无呼号实例"
          message="创建实例后可在此分配所有者。"
        />
        <label v-else class="qsl-block qsl-max-w-3xl">
          <span class="qsl-mb-2 qsl-block qsl-text-sm">目标呼号实例</span>
          <select
            :value="id"
            :disabled="saving"
            class="qsl-h-9 qsl-w-full qsl-rounded qsl-border qsl-border-gray-300 qsl-bg-white qsl-px-3"
            @change="select"
          >
            <option value="" disabled>请选择实例</option>
            <option
              v-for="instance in instances.data.value.items"
              :key="instance.callsignId"
              :value="instance.callsignId"
            >
              {{ instance.callsign }} · {{ instance.callsignId
              }}{{ instance.ready ? '' : ' · 创建未完成' }}{{ instance.blocked ? ' · 已封锁' : '' }}
            </option>
          </select>
        </label>
        <RequestState
          :loading="current.loading.value"
          :failure="current.failure.value"
          @retry="refreshCurrent"
        />
        <VAlert
          v-if="error"
          :closable="false"
          type="error"
          title="请核对实际结果"
          :description="error"
          role="alert"
        />
        <VAlert v-if="success" :closable="false" type="success" :title="success" role="status" />
        <template v-if="current.data.value">
          <VCard title="当前实例">
            <div class="qsl-space-y-2 qsl-break-all qsl-text-sm">
              <p>{{ current.data.value.callsign }} · {{ current.data.value.callsignId }}</p>
              <p>当前所有者：{{ current.data.value.ownerUsername }}</p>
              <p>
                绑定账号创建时间：{{
                  current.data.value.ownerAccountCreatedAt
                    ? time(current.data.value.ownerAccountCreatedAt)
                    : '尚未绑定账号身份'
                }}
              </p>
              <p>
                实例状态：{{ current.data.value.ready ? '已就绪' : '创建未完成' }} ·
                {{ current.data.value.blocked ? '已封锁' : '未封锁' }}
              </p>
              <p>
                原创建人：{{ current.data.value.createdBy }} ·
                {{ time(current.data.value.createdAt) }}
              </p>
              <p>
                最近修改：{{ current.data.value.updatedBy }} ·
                {{ time(current.data.value.updatedAt) }}
              </p>
            </div>
            <VButton class="qsl-mt-4" :disabled="busy" @click="refreshCurrent"
              >重新读取实际状态</VButton
            >
          </VCard>
          <VAlert
            v-if="current.data.value.ownerBindingRequired"
            :closable="false"
            type="warning"
            title="此实例尚未绑定所有者账号身份"
            description="不会按用户名自动继承。请查验实际接续账号；同名账号也须由超管明确确认重新绑定。"
          />
          <VAlert
            v-if="current.data.value.auditPending"
            :closable="false"
            type="warning"
            title="实例审计待补记"
            description="先补记已保存的操作审计，再办理下一次分配。"
          >
            <template #actions
              ><VButton :loading="saving" :disabled="busy" @click="retryAudit"
                >补记审计</VButton
              ></template
            >
          </VAlert>
          <VCard title="分配所有者">
            <div class="qsl-max-w-3xl qsl-space-y-4">
              <p class="qsl-text-sm qsl-text-gray-600">
                将替换本实例唯一当前所有者，并撤销本实例全部共享授权，由新所有者重新授予。新账号已有实例和其他实例均不受影响；原实例
                ID、创建人和业务历史保留。
              </p>
              <FormKit
                v-model="username"
                type="text"
                label="新所有者准确用户名 *"
                :delay="0"
                :disabled="busy || current.data.value.auditPending"
                help="输入 Halo 登录用户名。目标必须为当前有效的呼号管理员，查验后请核对账号身份。"
              />
              <VButton
                :loading="checking"
                :disabled="busy || current.data.value.auditPending || !username.trim()"
                @click="checkTarget"
                >查验账号</VButton
              >
              <VAlert
                v-if="target"
                :closable="false"
                :type="target.eligible ? 'info' : 'warning'"
                :title="`${target.displayName || target.username} · ${target.username}`"
              >
                <template #description
                  ><p>账号创建于 {{ time(target.accountCreatedAt) }}</p>
                  <p>
                    {{
                      target.eligible
                        ? '账号符合条件，请核对后确认分配。'
                        : '此账号当前不符合呼号管理员条件，不能分配。'
                    }}
                  </p></template
                >
              </VAlert>
              <p v-if="sameOwner" class="qsl-text-sm qsl-text-gray-500">
                该账号已是当前所有者，无需重新分配；现有共享授权保持不变。
              </p>
              <VButton
                type="danger"
                :loading="saving"
                :disabled="
                  busy || !target?.eligible || sameOwner || current.data.value.auditPending
                "
                @click="confirmAssignment"
                >核对并分配</VButton
              >
            </div>
          </VCard>
        </template>
      </template>
    </div>
  </section>
</template>
