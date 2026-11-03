<script setup lang="ts">
import {
  IconTeam,
  VAlert,
  VButton,
  VCard,
  VEmpty,
  VEntity,
  VEntityContainer,
  VEntityField,
  VPageHeader,
} from '@halo-dev/components'
import { computed, onMounted, ref } from 'vue'
import { api, requestFailure, writeFailure, type CallsignInstance } from '../api'
import RequestState from '../components/RequestState.vue'
import InstanceBlockActions from '../components/InstanceBlockActions.vue'
import { governanceApi, type InstanceGovernanceView } from '../governance-api'
import type { RequestFailure } from '../api'
import TimeDisplaySwitch from '../components/TimeDisplaySwitch.vue'
import { createSubmission } from '../submission'
import { displayInstant, displayTimeText } from '../time-display'
import { useScopedRequest } from '../use-scoped-request'
import { useTimeDisplay } from '../use-time-display'
import { useUnsavedForm } from '../use-unsaved-form'

const { data, loading, failure, run } =
  useScopedRequest<Awaited<ReturnType<typeof api.instances>>>()
const governance = useScopedRequest<Awaited<ReturnType<typeof governanceApi.list>>>()
const callsign = ref('')
const { timeZone } = useTimeDisplay()
const saving = ref(false)
const saveError = ref('')
const createdId = ref('')
const completingId = ref('')
const completionError = ref('')
const submission = createSubmission()
const dirty = computed(() => callsign.value.trim().length > 0)
useUnsavedForm(dirty, saving)
onMounted(load)

async function load() {
  if (saving.value || loading.value) return
  const previous = data.value
  await run(api.instances)
  if (failure.value && !failure.value.forbidden) data.value = previous
  await loadGovernance()
}

async function loadGovernance() {
  if (data.value?.canManageSiteGovernance && !failure.value?.forbidden) {
    await governance.run(governanceApi.list)
  } else {
    governance.clear()
  }
}

function governanceUpdated(instance: InstanceGovernanceView) {
  if (!governance.data.value) return
  governance.data.value = {
    items: governance.data.value.items.map((item) =>
      item.callsignId === instance.callsignId ? instance : item,
    ),
  }
}

function governanceDenied(result: RequestFailure) {
  governance.clear()
  governance.failure.value = result
}

async function refreshAfterWrite() {
  try {
    data.value = await api.instances()
    failure.value = undefined
    await loadGovernance()
  } catch (error) {
    const result = requestFailure(error)
    failure.value = result
    if (result.forbidden) data.value = undefined
  }
}

function acceptCompleted(instance: CallsignInstance) {
  createdId.value = instance.callsignId
  if (data.value) {
    data.value = {
      ...data.value,
      items: [
        instance,
        ...data.value.items.filter((item) => item.callsignId !== instance.callsignId),
      ],
      incompleteItems: data.value.incompleteItems.filter(
        (item) => item.callsignId !== instance.callsignId,
      ),
    }
  }
}

async function createInstance() {
  if (saving.value || loading.value || !callsign.value.trim()) return
  if (callsign.value.includes('/')) {
    saveError.value = '请填写不含 /P、/MM 等后缀的主呼号。'
    return
  }
  saving.value = true
  saveError.value = ''
  createdId.value = ''
  try {
    const input = { callsign: callsign.value.trim() }
    const created = await api.createInstance({ ...input, requestId: submission.forBody(input) })
    callsign.value = ''
    submission.reset()
    acceptCompleted(created)
    await refreshAfterWrite()
  } catch (error) {
    const result = writeFailure(error)
    saveError.value = result.message
    if (result.forbidden) {
      data.value = undefined
      failure.value = result
    } else {
      await refreshAfterWrite()
    }
  } finally {
    saving.value = false
  }
}

async function completeInstance(callsignId: string) {
  if (saving.value || loading.value) return
  saving.value = true
  completingId.value = callsignId
  completionError.value = ''
  createdId.value = ''
  try {
    acceptCompleted(await api.completeInstance(callsignId))
    await refreshAfterWrite()
  } catch (error) {
    const result = writeFailure(error)
    completionError.value = result.message
    if (result.forbidden) {
      data.value = undefined
      failure.value = result
    }
  } finally {
    saving.value = false
    completingId.value = ''
  }
}

function createdAt(value: string) {
  return displayTimeText(displayInstant(value, timeZone.value))
}
</script>

<template>
  <section class="qsl-min-w-0">
    <VPageHeader title="团队管理">
      <template #icon><IconTeam /></template>
    </VPageHeader>
    <div class="qsl-space-y-4 qsl-p-4">
      <TimeDisplaySwitch />
      <p class="qsl-text-xs qsl-text-gray-500">
        范围：团队（站点） · 只显示当前账号有权访问的呼号实例
      </p>
      <RequestState :loading="loading" :failure="failure" @retry="load" />
      <p v-if="failure && data" class="qsl-text-xs qsl-text-gray-500">
        下方保留上次已读取的实例结果，请重新读取确认最新状态。
      </p>
      <VAlert v-if="saveError" :closable="false" type="error" title="请核对创建结果" role="alert">
        <template #description>
          <p>{{ saveError }}</p>
          <p class="qsl-mt-2">
            原输入仍保留。可重新读取实例列表，在“未完成的实例创建”中核对并继续，或在可访问实例中查看实际结果。
          </p>
        </template>
        <template #actions
          ><VButton :disabled="saving || loading" @click="load">重新读取实例列表</VButton></template
        >
      </VAlert>
      <VAlert
        v-if="completionError"
        :closable="false"
        type="error"
        title="请核对继续创建的结果"
        :description="completionError"
        role="alert"
      >
        <template #actions
          ><VButton :disabled="saving || loading" @click="load">重新读取实例列表</VButton></template
        >
      </VAlert>
      <VAlert
        v-if="createdId"
        :closable="false"
        type="success"
        title="实例与默认活动已保存。请在可访问实例中选择进入。"
        role="status"
      />
      <template v-if="data">
        <VCard v-if="data.canManageSiteGovernance" title="备份与恢复">
          <p class="qsl-mb-3 qsl-text-sm qsl-text-gray-600">
            备份全部 QSL 数据，或在空目标上预检并恢复备份。
          </p>
          <VButton :route="{ name: 'QslBackup' }">备份与恢复</VButton>
        </VCard>
        <VCard v-if="data.canManageSiteGovernance" title="实例治理">
          <p class="qsl-mb-3 qsl-text-sm qsl-text-gray-600">
            分配既有实例所有者，或手动封锁、解封。封锁后，已有卡片按当前有效授权完整续办，原收件确认链接继续有效；新建卡片及其他业务写入暂停。解封不恢复已撤销或失效的共享授权，库存和寄送事实保持。
          </p>
          <VButton :route="{ name: 'QslCallsignAssignment' }">呼号分配</VButton>
          <RequestState
            :loading="governance.loading.value"
            :failure="governance.failure.value"
            @retry="loadGovernance"
          />
          <template v-if="governance.data.value">
            <VEmpty
              v-if="!governance.data.value.items.length"
              title="尚无呼号实例"
              message="创建实例后可在此治理。"
            />
            <VEntityContainer v-else>
              <VEntity v-for="instance in governance.data.value.items" :key="instance.callsignId">
                <template #start
                  ><VEntityField>
                    <template #title
                      ><span class="qsl-whitespace-normal qsl-break-all">{{
                        instance.callsign
                      }}</span></template
                    >
                    <template #description
                      ><div
                        class="qsl-space-y-1 qsl-whitespace-normal qsl-text-xs qsl-text-gray-500"
                      >
                        <p class="qsl-break-all">{{ instance.callsignId }}</p>
                        <p>
                          当前所有者：{{ instance.ownerUsername }} ·
                          {{ instance.ready ? '已就绪' : '创建未完成' }} ·
                          {{ instance.blocked ? '已封锁' : '未封锁' }}
                        </p>
                        <p v-if="instance.ownerBindingRequired">
                          所有者账号身份尚未绑定，需超管明确接续。
                        </p>
                      </div></template
                    >
                  </VEntityField></template
                >
                <template #end
                  ><InstanceBlockActions
                    :instance="instance"
                    @updated="governanceUpdated"
                    @access-denied="governanceDenied"
                /></template>
              </VEntity>
            </VEntityContainer>
          </template>
        </VCard>
        <VCard v-if="data.canManageSiteGrants" title="团队授权"
          ><VButton :route="{ name: 'QslTeamGrants' }">授权管理</VButton></VCard
        >
        <VCard v-if="data.canCreate" title="创建我方呼号">
          <form
            class="qsl-flex qsl-flex-col qsl-items-start qsl-gap-3 sm:qsl-flex-row sm:qsl-gap-4"
            @submit.prevent="createInstance"
          >
            <div class="qsl-w-full sm:qsl-max-w-lg">
              <FormKit
                v-model="callsign"
                type="text"
                label="主呼号 *"
                required
                maxlength="64"
                placeholder="例如 BI1KBU"
                :disabled="saving"
                :delay="0"
                help="相同呼号可以创建独立实例；创建时同时建立唯一默认活动。"
              />
            </div>
            <VButton
              type="secondary"
              :loading="saving && !completingId"
              :disabled="saving || loading || !dirty"
              class="sm:qsl-mt-9"
              @click="createInstance"
              >创建实例</VButton
            >
          </form>
        </VCard>
        <VCard
          v-if="data.incompleteItems.length"
          title="未完成的实例创建"
          :body-class="['!qsl-p-0']"
        >
          <p class="qsl-px-4 qsl-py-3 qsl-text-xs qsl-text-gray-500">
            继续完成原实例与默认活动，保留原 ID 和创建记录；完成后才能进入业务页面。
          </p>
          <VEntityContainer>
            <VEntity v-for="instance in data.incompleteItems" :key="instance.callsignId">
              <template #start
                ><VEntityField>
                  <template #title
                    ><span class="qsl-whitespace-normal qsl-break-all">{{
                      instance.callsign
                    }}</span></template
                  >
                  <template #description
                    ><div class="qsl-space-y-1 qsl-whitespace-normal qsl-text-xs qsl-text-gray-500">
                      <p class="qsl-break-all">{{ instance.callsignId }}</p>
                      <p>创建于 {{ createdAt(instance.createdAt) }}</p>
                      <p>管理者：{{ instance.ownerUsername }} · 创建尚未完成</p>
                    </div></template
                  >
                </VEntityField></template
              >
              <template #end
                ><VButton
                  size="sm"
                  :loading="completingId === instance.callsignId"
                  :disabled="saving || loading"
                  @click="completeInstance(instance.callsignId)"
                  >继续创建</VButton
                ></template
              >
            </VEntity>
          </VEntityContainer>
        </VCard>
        <VCard title="可访问实例" :body-class="['!qsl-p-0']">
          <VEmpty
            v-if="data.items.length === 0"
            title="尚无可访问的呼号实例"
            :message="data.canCreate ? '创建我方呼号后即可开始录入通联。' : '请联系呼号管理员。'"
          />
          <VEntityContainer v-else>
            <VEntity v-for="instance in data.items" :key="instance.callsignId">
              <template #start>
                <VEntityField>
                  <template #title
                    ><span
                      class="qsl-whitespace-normal qsl-break-all qsl-text-sm qsl-font-medium qsl-text-gray-900"
                      >{{ instance.callsign }}</span
                    ></template
                  >
                  <template #description>
                    <div class="qsl-space-y-1 qsl-whitespace-normal qsl-text-xs qsl-text-gray-500">
                      <p class="qsl-break-all">{{ instance.callsignId }}</p>
                      <p>创建于 {{ createdAt(instance.createdAt) }}</p>
                      <p>
                        管理者：{{ instance.ownerUsername }} · 默认活动：{{
                          instance.defaultActivity.name
                        }}
                      </p>
                    </div>
                  </template>
                </VEntityField>
              </template>
              <template #end>
                <VButton
                  size="sm"
                  :route="{
                    name: 'QslCallsignProfile',
                    query: { callsignId: instance.callsignId },
                  }"
                  >基本资料</VButton
                >
                <VButton
                  size="sm"
                  :route="{
                    name: 'QslContactsOverview',
                    query: { callsignId: instance.callsignId },
                  }"
                  >进入通联业务</VButton
                >
              </template>
            </VEntity>
          </VEntityContainer>
        </VCard>
      </template>
    </div>
  </section>
</template>
