<script setup lang="ts">
import { VAlert, VButton, VCard, VModal } from '@halo-dev/components'
import { computed, onMounted, onScopeDispose, ref } from 'vue'
import {
  retentionApi,
  type RetentionPolicy,
  type RetentionPreview,
  type RetentionSettings,
} from '../audit-retention-api'
import { displayInstant, displayTimeText } from '../time-display'
import { useTimeDisplay } from '../use-time-display'
import { useScopedRequest } from '../use-scoped-request'
import RequestState from './RequestState.vue'

const state = useScopedRequest<RetentionSettings>()
const action = useScopedRequest<RetentionSettings>()
const preview = useScopedRequest<RetentionPreview>()
const mode = ref<RetentionPolicy['mode']>('FOREVER')
const days = ref('')
const validation = ref('')
const confirmCleanup = ref(false)
const { timeZone, label } = useTimeDisplay()
const busy = computed(() => state.loading.value || action.loading.value || preview.loading.value)
const running = computed(() => state.data.value?.lastCleanup?.status === 'RUNNING')
const locked = computed(() => busy.value || running.value || state.data.value?.auditPending)
const statusText = {
  RUNNING: '清理进行中',
  COMPLETED: '清理完成',
  FAILED: '清理未完成',
  INTERRUPTED: '清理中断',
}

async function load() {
  const result = await state.run(retentionApi.get)
  if (result) {
    mode.value = result.policy.mode
    days.value = result.policy.days == null ? '' : String(result.policy.days)
  }
}

async function prepare() {
  validation.value = ''
  if (
    mode.value === 'DAYS' &&
    (!/^[1-9]\d*$/.test(days.value) || Number(days.value) > 2147483647)
  ) {
    validation.value = '请填写大于零的整数天数。'
    return
  }
  await preview.run(() =>
    retentionApi.preview({
      mode: mode.value,
      days: mode.value === 'DAYS' ? Number(days.value) : null,
    }),
  )
}

async function save() {
  const input = preview.data.value
  if (!input) return
  preview.clear()
  await action.run(() => retentionApi.save(input))
  await load()
}

async function cleanup() {
  const current = state.data.value
  confirmCleanup.value = false
  if (!current) return
  await action.run(() => retentionApi.cleanup(current.version))
  await load()
}

async function retry() {
  await action.run(retentionApi.retryAudit)
  await load()
}

onMounted(load)
const polling = window.setInterval(() => {
  if (running.value && !busy.value) void load()
}, 5000)
onScopeDispose(() => window.clearInterval(polling))
</script>

<template>
  <VCard title="审计保留与清理">
    <div class="qsl-space-y-4">
      <p class="qsl-text-sm qsl-text-gray-600">
        默认永久保留。按天保留时，以日志登记的 UTC 日期为准，今天计入保留天数。自动检查在每日 UTC
        00:15 后进行，错过时在启动后检查；也可手动触发。
      </p>
      <RequestState :loading="state.loading.value" :failure="state.failure.value" @retry="load" />
      <RequestState :loading="action.loading.value" :failure="action.failure.value" @retry="load" />
      <RequestState
        :loading="preview.loading.value"
        :failure="preview.failure.value"
        @retry="prepare"
      />
      <template v-if="state.data.value">
        <VAlert
          v-if="state.data.value.auditPending"
          type="warning"
          :closable="false"
          title="维护操作已保存，审计待补记"
          description="请先补记再修改策略或清理。"
        >
          <template #actions>
            <VButton :disabled="busy" @click="retry">补记审计</VButton>
          </template>
        </VAlert>
        <form class="qsl-flex qsl-flex-wrap qsl-items-end qsl-gap-3" @submit.prevent="prepare">
          <FormKit
            v-model="mode"
            type="select"
            label="保留方式"
            :options="[
              { label: '永久保留', value: 'FOREVER' },
              { label: '按天保留', value: 'DAYS' },
            ]"
            :disabled="locked"
            outer-class="!qsl-py-0"
          />
          <FormKit
            v-if="mode === 'DAYS'"
            v-model="days"
            type="text"
            inputmode="numeric"
            label="保留天数（含今天）"
            :disabled="locked"
            :delay="0"
            outer-class="!qsl-py-0"
          />
          <VButton type="secondary" :disabled="locked" @click="prepare">预览并保存</VButton>
          <VButton
            type="danger"
            :disabled="locked || state.data.value.policy.mode === 'FOREVER'"
            @click="confirmCleanup = true"
            >立即检查并清理</VButton
          >
          <VButton :disabled="busy" @click="load">刷新</VButton>
        </form>
        <p v-if="validation" class="qsl-text-sm qsl-text-red-600">{{ validation }}</p>
        <p class="qsl-text-xs qsl-text-gray-500">
          当前生效：{{
            state.data.value.policy.mode === 'FOREVER'
              ? '永久保留'
              : `${state.data.value.policy.days} 个 UTC 自然日`
          }}。
          <template v-if="state.data.value.keepFrom"
            >仅清理 {{ state.data.value.keepFrom }} 之前登记的审计日志。</template
          >
          清理不会删除业务记录、改变库存或任务结果。已经清理的审计不会因延长保留期而恢复。
        </p>
        <div
          v-if="state.data.value.lastCleanup"
          class="qsl-space-y-1 qsl-border-t qsl-pt-3 qsl-text-sm"
        >
          <p>
            {{ statusText[state.data.value.lastCleanup.status] }} · 已删除
            {{ state.data.value.lastCleanup.deletedDocuments }} 份日志存档
          </p>
          <p class="qsl-text-xs qsl-text-gray-500">
            {{ state.data.value.lastCleanup.automatic ? '自动' : '手动' }}检查 ·
            {{ state.data.value.lastCleanup.actor }} · 开始：{{
              displayTimeText(displayInstant(state.data.value.lastCleanup.startedAt, timeZone))
            }}（{{ label }}）
          </p>
          <p v-if="state.data.value.lastCleanup.message" class="qsl-text-amber-700">
            {{ state.data.value.lastCleanup.message }}
          </p>
        </div>
      </template>
    </div>
    <VModal
      v-if="preview.data.value"
      :mount-to-body="true"
      :layer-closable="false"
      title="确认审计保留策略"
      :width="560"
      @close="preview.clear"
    >
      <div class="qsl-space-y-3 qsl-text-sm">
        <p v-if="preview.data.value.keepFrom">
          保留 {{ preview.data.value.policy.days }} 个 UTC 自然日；从
          {{ preview.data.value.keepFrom }} 起保留。 此前的
          {{ preview.data.value.expiredDocuments }} 份日志存档将在自动检查时纳入清理。
        </p>
        <p v-else>改为永久保留，停止按期限清理。</p>
        <p>
          删除后的旧操作过程和字段变化将无法查询，业务记录保持。保存后在下次自动检查时生效，也可手动触发清理。
        </p>
      </div>
      <template #footer>
        <VButton type="secondary" @click="save">确认保存</VButton>
        <VButton @click="preview.clear">取消</VButton>
      </template>
    </VModal>
    <VModal
      v-if="confirmCleanup && state.data.value"
      :mount-to-body="true"
      :layer-closable="false"
      title="立即检查并清理"
      :width="560"
      @close="confirmCleanup = false"
    >
      <div class="qsl-space-y-3 qsl-text-sm">
        <p>
          按当前 {{ state.data.value.policy.days }} 天策略，清理
          {{ state.data.value.keepFrom }} 之前登记的审计日志。
        </p>
        <p>操作不可撤销。关闭页面后仍会继续，可以稍后刷新查看结果。</p>
      </div>
      <template #footer>
        <VButton type="danger" @click="cleanup">确认清理</VButton>
        <VButton @click="confirmCleanup = false">取消</VButton>
      </template>
    </VModal>
  </VCard>
</template>
