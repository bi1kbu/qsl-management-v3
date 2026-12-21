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
import {
  api,
  requestFailure,
  writeFailure,
  type CallsignInstance,
  type RequestFailure,
} from '../api'
import { governanceApi, type InstanceGovernanceView } from '../governance-api'
import InstanceBlockActions from '../components/InstanceBlockActions.vue'
import ApplicationDefaultInstance from '../components/ApplicationDefaultInstance.vue'
import PageHeaderContext from '../components/PageHeaderContext.vue'
import RequestState from '../components/RequestState.vue'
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
const reading = computed(() => loading.value || governance.loading.value)
useUnsavedForm(dirty, saving)
onMounted(load)

async function load() {
  if (saving.value || reading.value) return
  const previous = data.value
  await run(api.instances)
  if (failure.value && !failure.value.forbidden) data.value = previous
  await loadGovernance()
}

async function loadGovernance() {
  if (data.value?.canManageSiteGovernance && !failure.value) {
    await governance.run(governanceApi.list)
    if (governance.failure.value?.forbidden) deny(governance.failure.value)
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

function deny(result: RequestFailure) {
  data.value = undefined
  failure.value = result
  createdId.value = ''
  governance.clear()
}

async function refreshAfterWrite() {
  try {
    data.value = await api.instances()
    failure.value = undefined
    await loadGovernance()
  } catch (error) {
    const result = requestFailure(error)
    failure.value = result
    governance.clear()
    if (result.forbidden) deny(result)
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
  if (saving.value || reading.value || failure.value || !data.value?.canCreate || !dirty.value)
    return
  if (callsign.value.includes('/')) {
    saveError.value = '请填写不含 /P、/MM 等后缀的主呼号。'
    return
  }
  saving.value = true
  saveError.value = ''
  createdId.value = ''
  try {
    const input = { callsign: callsign.value.trim().toUpperCase() }
    const created = await api.createInstance({ ...input, requestId: submission.forBody(input) })
    callsign.value = ''
    submission.reset()
    acceptCompleted(created)
    await refreshAfterWrite()
  } catch (error) {
    const result = writeFailure(error)
    saveError.value = result.message
    if (result.forbidden) deny(result)
    else await refreshAfterWrite()
  } finally {
    saving.value = false
  }
}

function canComplete(callsignId: string) {
  if (!data.value?.canCreate || failure.value) return false
  if (data.value.canManageSiteGovernance) {
    const instance = governance.data.value?.items.find((item) => item.callsignId === callsignId)
    return !!instance && !instance.ready && !instance.blocked
  }
  return data.value.incompleteItems.some((item) => item.callsignId === callsignId)
}

async function completeInstance(callsignId: string) {
  if (saving.value || reading.value || !canComplete(callsignId)) return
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
    if (result.forbidden) deny(result)
    else await refreshAfterWrite()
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
    <VPageHeader title="实例管理">
      <template #icon><IconTeam /></template>
      <template #actions><PageHeaderContext scope="全站" /></template>
    </VPageHeader>
    <div class="qsl-space-y-4 qsl-p-4">
      <RequestState :loading="loading" :failure="failure" @retry="load" />
      <p v-if="failure && data" class="qsl-text-xs qsl-text-gray-500">
        下方保留上次已读取的实例结果，请重新读取确认最新状态。
      </p>
      <VAlert v-if="saveError" :closable="false" type="error" title="请核对创建结果" role="alert">
        <template #description>
          <p>{{ saveError }}</p>
          <p class="qsl-mt-2">
            原输入仍保留。请重新读取实例列表，核对实际结果；创建未完成时可继续原实例。
          </p>
        </template>
        <template #actions>
          <VButton :disabled="saving || reading" @click="load">重新读取实例列表</VButton>
        </template>
      </VAlert>
      <VAlert
        v-if="completionError"
        :closable="false"
        type="error"
        title="请核对继续创建的结果"
        :description="completionError"
        role="alert"
      >
        <template #actions>
          <VButton :disabled="saving || reading" @click="load">重新读取实例列表</VButton>
        </template>
      </VAlert>
      <VAlert
        v-if="createdId"
        :closable="false"
        type="success"
        title="实例与默认活动已保存。"
        role="status"
      >
        <template #actions>
          <VButton :route="{ name: 'QslContactsOverview', query: { callsignId: createdId } }"
            >进入通联业务</VButton
          >
        </template>
      </VAlert>
      <template v-if="data">
        <ApplicationDefaultInstance
          v-if="data.canManageSiteGovernance"
          :instances="data.items"
          :incomplete="data.incompleteItems"
        />
        <VCard v-if="data.canCreate" title="创建实例">
          <form
            class="qsl-flex qsl-flex-wrap qsl-items-end qsl-gap-3"
            @submit.prevent="createInstance"
          >
            <div class="qsl-w-full sm:qsl-w-72">
              <FormKit
                v-model="callsign"
                type="text"
                label="呼号 *"
                input-class="qsl-uppercase"
                outer-class="!qsl-m-0 !qsl-py-0"
                required
                maxlength="64"
                placeholder="例如 BI1KBU"
                :disabled="saving"
                :delay="0"
              />
            </div>
            <VButton
              type="secondary"
              :loading="saving && !completingId"
              :disabled="saving || reading || !!failure || !dirty"
              @click="createInstance"
              >创建实例</VButton
            >
          </form>
          <p class="qsl-mt-2 qsl-text-xs qsl-text-gray-500">
            当前账号成为所有者。主呼号全站唯一，创建实例时同时建立默认活动。
          </p>
        </VCard>
        <VCard v-if="data.canManageSiteGovernance" title="全部实例" :body-class="['!qsl-p-0']">
          <template #footer>
            <VButton :disabled="saving || reading" @click="load">刷新列表</VButton>
          </template>
          <RequestState
            :loading="governance.loading.value"
            :failure="governance.failure.value"
            @retry="load"
          />
          <template v-if="governance.data.value">
            <VEmpty
              v-if="!governance.data.value.items.length"
              title="尚无呼号实例"
              message="创建实例后可在此管理。"
            />
            <VEntityContainer v-else class="qsl-entity-list">
              <VEntity v-for="instance in governance.data.value.items" :key="instance.callsignId">
                <template #start>
                  <VEntityField>
                    <template #title>
                      <span class="qsl-whitespace-normal qsl-break-all">{{
                        instance.callsign
                      }}</span>
                    </template>
                    <template #description>
                      <div
                        class="qsl-space-y-1 qsl-whitespace-normal qsl-text-xs qsl-text-gray-500"
                      >
                        <p class="qsl-break-all">{{ instance.callsignId }}</p>
                        <p>
                          所有者：{{ instance.ownerUsername }} ·
                          {{ instance.ready ? '已就绪' : '创建未完成' }} ·
                          {{ instance.blocked ? '已封锁' : '未封锁' }}
                        </p>
                        <p>创建于 {{ createdAt(instance.createdAt) }}</p>
                        <p v-if="instance.ownerBindingRequired">
                          所有者账号身份尚未绑定，请查验账号后明确更换所有者。
                        </p>
                        <p v-if="!instance.ready && instance.blocked">
                          实例已封锁，请先解除封锁再继续创建。
                        </p>
                      </div>
                    </template>
                  </VEntityField>
                </template>
                <template #end>
                  <div class="qsl-space-y-3">
                    <div v-if="instance.ready" class="qsl-flex qsl-flex-wrap qsl-gap-2">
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
                    </div>
                    <VButton
                      v-if="!instance.ready"
                      size="sm"
                      :loading="completingId === instance.callsignId"
                      :disabled="saving || reading || !canComplete(instance.callsignId)"
                      @click="completeInstance(instance.callsignId)"
                      >继续创建</VButton
                    >
                    <InstanceBlockActions
                      :instance="instance"
                      @updated="governanceUpdated"
                      @access-denied="deny"
                    />
                  </div>
                </template>
              </VEntity>
            </VEntityContainer>
          </template>
        </VCard>
        <template v-else>
          <VCard
            v-if="data.canCreate && data.incompleteItems.length"
            title="未完成的实例创建"
            :body-class="['!qsl-p-0']"
          >
            <p class="qsl-px-4 qsl-py-3 qsl-text-xs qsl-text-gray-500">
              继续完成原实例与默认活动，保留原 ID 和创建记录。
            </p>
            <VEntityContainer class="qsl-entity-list">
              <VEntity v-for="instance in data.incompleteItems" :key="instance.callsignId">
                <template #start>
                  <VEntityField>
                    <template #title>
                      <span class="qsl-whitespace-normal qsl-break-all">{{
                        instance.callsign
                      }}</span>
                    </template>
                    <template #description>
                      <div
                        class="qsl-space-y-1 qsl-whitespace-normal qsl-text-xs qsl-text-gray-500"
                      >
                        <p class="qsl-break-all">{{ instance.callsignId }}</p>
                        <p>创建于 {{ createdAt(instance.createdAt) }}</p>
                        <p>所有者：{{ instance.ownerUsername }} · 创建尚未完成</p>
                      </div>
                    </template>
                  </VEntityField>
                </template>
                <template #end>
                  <VButton
                    size="sm"
                    :loading="completingId === instance.callsignId"
                    :disabled="saving || reading || !canComplete(instance.callsignId)"
                    @click="completeInstance(instance.callsignId)"
                    >继续创建</VButton
                  >
                </template>
              </VEntity>
            </VEntityContainer>
          </VCard>
          <VCard title="可访问实例" :body-class="['!qsl-p-0']">
            <template #footer>
              <VButton :disabled="saving || reading" @click="load">刷新列表</VButton>
            </template>
            <VEmpty
              v-if="!data.items.length"
              title="尚无可访问的呼号实例"
              :message="data.canCreate ? '创建我方呼号后即可开始录入通联。' : '请联系呼号管理员。'"
            />
            <VEntityContainer v-else class="qsl-entity-list">
              <VEntity v-for="instance in data.items" :key="instance.callsignId">
                <template #start>
                  <VEntityField>
                    <template #title>
                      <span class="qsl-whitespace-normal qsl-break-all">{{
                        instance.callsign
                      }}</span>
                    </template>
                    <template #description>
                      <div
                        class="qsl-space-y-1 qsl-whitespace-normal qsl-text-xs qsl-text-gray-500"
                      >
                        <p class="qsl-break-all">{{ instance.callsignId }}</p>
                        <p>创建于 {{ createdAt(instance.createdAt) }}</p>
                        <p>
                          所有者：{{ instance.ownerUsername }} · 默认活动：{{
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
      </template>
    </div>
  </section>
</template>
