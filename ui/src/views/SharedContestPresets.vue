<script setup lang="ts">
import {
  Dialog,
  IconSettings,
  Toast,
  VAlert,
  VButton,
  VCard,
  VPageHeader,
} from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import { contestPresetApi, type ContestPreset, type SharedContestPreset } from '../activity-api'
import { copyContestPreset, emptyContestPreset } from '../contest-preset-form'
import { writeFailure } from '../request-failure'
import { createSubmission } from '../submission'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'
import AuditPendingNotice from '../components/AuditPendingNotice.vue'
import ActivityPresetEditor from '../components/ActivityPresetEditor.vue'
import ListPagination from '../components/ListPagination.vue'
import PageHeaderContext from '../components/PageHeaderContext.vue'
import RequestState from '../components/RequestState.vue'

const list = useScopedRequest<Awaited<ReturnType<typeof contestPresetApi.list>>>()
const page = ref(1)
const load = () => list.run(() => contestPresetApi.list(page.value))
watch(page, load, { immediate: true })

const editing = ref(false)
const selected = ref<SharedContestPreset>()
const starter = useScopedRequest<ContestPreset>()
const presetReady = computed(() => Boolean(selected.value || starter.data.value))
const form = ref({ name: '', preset: emptyContestPreset(), archived: false })
const baseline = ref('')
const busy = ref(false)
const error = ref('')
const dirty = computed(() => editing.value && JSON.stringify(form.value) !== baseline.value)
const submission = createSubmission()
useUnsavedForm(dirty, busy)

async function loadStarter() {
  const preset = await starter.run(() => contestPresetApi.starter())
  if (!preset || selected.value) return
  form.value.preset = copyContestPreset(preset)
  baseline.value = JSON.stringify({ name: '', preset: form.value.preset, archived: false })
}

function open(item?: SharedContestPreset) {
  if (busy.value) return
  const reset = () => {
    starter.clear()
    selected.value = item
    form.value = item
      ? { name: item.name, preset: copyContestPreset(item.preset), archived: item.archived }
      : { name: '', preset: emptyContestPreset(), archived: false }
    baseline.value = JSON.stringify(form.value)
    error.value = ''
    submission.reset()
    editing.value = true
    if (!item) void loadStarter()
  }
  if (dirty.value) {
    Dialog.warning({ title: '放弃未保存的预设修改？', showCancel: true, onConfirm: reset })
  } else reset()
}

async function save() {
  if (busy.value || !presetReady.value || selected.value?.auditPending) return
  busy.value = true
  error.value = ''
  try {
    const input = {
      ...form.value,
      name: form.value.name.trim(),
      preset: copyContestPreset(form.value.preset),
    }
    const item = selected.value
    const saved = item
      ? await contestPresetApi.update(item.id, { ...input, version: item.version })
      : await contestPresetApi.create({ ...input, requestId: submission.forBody(input) })
    baseline.value = JSON.stringify(form.value)
    selected.value = saved
    submission.reset()
    Toast.success('共享竞赛预设已保存。')
    await load()
  } catch (cause) {
    error.value = writeFailure(cause).message
  } finally {
    busy.value = false
  }
}

async function retryAudit() {
  if (!selected.value?.auditPending || busy.value) return
  busy.value = true
  error.value = ''
  try {
    selected.value = await contestPresetApi.retryAudit(selected.value.id)
    await load()
  } catch (cause) {
    error.value = writeFailure(cause).message
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <section class="qsl-min-w-0">
    <VPageHeader title="共享竞赛预设">
      <template #icon><IconSettings /></template>
      <template #actions><PageHeaderContext scope="全站" /></template>
    </VPageHeader>
    <div class="qsl-space-y-4 qsl-p-4">
      <VCard title="预设库">
        <div class="qsl-space-y-3">
          <VButton :disabled="busy" @click="open()">新建共享预设</VButton>
          <RequestState :loading="list.loading.value" :failure="list.failure.value" @retry="load" />
          <template v-if="list.data.value">
            <p v-if="!list.data.value.items.length" class="qsl-text-sm qsl-text-gray-500">
              暂无共享竞赛预设。
            </p>
            <ul v-else class="qsl-divide-y qsl-divide-gray-100">
              <li v-for="item in list.data.value.items" :key="item.id" class="qsl-list-row">
                <span
                  >{{ item.name }}{{ item.archived ? ' · 已停用' : ''
                  }}{{ item.auditPending ? ' · 审计待补记' : '' }}</span
                >
                <VButton size="sm" :disabled="busy" @click="open(item)">维护</VButton>
              </li>
            </ul>
            <ListPagination
              :page="page"
              :size="20"
              :total="list.data.value.total"
              @change="page = $event"
            />
          </template>
        </div>
      </VCard>
      <VCard v-if="editing" :title="selected ? '维护共享预设' : '新建共享预设'">
        <VAlert
          v-if="error"
          :closable="false"
          type="error"
          title="未完成操作"
          :description="error"
        />
        <AuditPendingNotice
          :pending="Boolean(selected?.auditPending)"
          :retrying="busy"
          :can-retry="!busy"
          @retry="retryAudit"
        />
        <form class="qsl-space-y-3" @submit.prevent="save">
          <FormKit
            v-model="form.name"
            label="预设名称"
            type="text"
            required
            :disabled="busy || selected?.auditPending"
          />
          <FormKit
            v-model="form.archived"
            label="停用共享预设"
            type="checkbox"
            :disabled="busy || selected?.auditPending"
          />
          <RequestState
            v-if="!presetReady"
            :loading="starter.loading.value"
            :failure="starter.failure.value"
            @retry="loadStarter"
          />
          <ActivityPresetEditor
            v-else
            v-model="form.preset"
            label="共享竞赛预设字段"
            :disabled="busy || selected?.auditPending"
          />
          <VButton
            type="secondary"
            :loading="busy"
            :disabled="busy || !presetReady || selected?.auditPending"
            @click="save"
            >保存预设</VButton
          >
        </form>
      </VCard>
    </div>
  </section>
</template>
