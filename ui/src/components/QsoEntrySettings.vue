<script setup lang="ts">
import { IconArrowRight, VButton, VDropdown } from '@halo-dev/components'
import { computed, nextTick, ref, useId } from 'vue'
import type { RequestFailure } from '../request-failure'
import ActivityPicker from './ActivityPicker.vue'

const edition = defineModel<'standard' | 'full'>('edition', { required: true })
const stackEnabled = defineModel<boolean>('stackEnabled', { required: true })
const props = defineProps<{
  callsignId: string
  stationCallsign: string
  activityId?: string
  activityName: string
  activityDisabled: boolean
  entryDisabled: boolean
  contest: boolean
  liveFollowing: boolean
  livePaused: boolean
}>()
const emit = defineEmits<{
  'activity-select': [id: string]
  'live-change': [following: boolean]
  'access-denied': [failure: RequestFailure]
}>()

const settingsId = useId()
const settingsOpen = ref(true)
const settingsToggle = ref<InstanceType<typeof VButton>>()
const activityPickerOpen = ref(false)
const timeSetting = computed(() =>
  props.livePaused ? 'paused' : props.liveFollowing ? 'live' : 'manual',
)

async function toggleSettings() {
  activityPickerOpen.value = false
  settingsOpen.value = !settingsOpen.value
  await nextTick()
  const button = settingsToggle.value?.$el
  if (button instanceof HTMLElement) button.focus({ preventScroll: !settingsOpen.value })
}

function selectActivity(id: string) {
  activityPickerOpen.value = false
  emit('activity-select', id)
}
</script>

<template>
  <div :hidden="!settingsOpen" class="qsl-entry-settings-bar qsl-flex qsl-items-start qsl-gap-2">
    <div
      v-if="settingsOpen"
      :id="settingsId"
      role="group"
      aria-label="录入设置"
      class="qsl-grid qsl-min-w-0 qsl-max-w-3xl qsl-flex-1 qsl-grid-cols-[minmax(0,1.25fr)_repeat(3,minmax(0,1fr))] qsl-gap-1 sm:qsl-grid-cols-[minmax(0,1.5fr)_repeat(3,minmax(0,1fr))] sm:qsl-gap-2"
    >
      <VDropdown
        v-model:shown="activityPickerOpen"
        placement="bottom-start"
        :disabled="activityDisabled"
        class="qsl-min-w-0"
      >
        <button
          type="button"
          class="qsl-entry-choice qsl-flex qsl-items-center qsl-gap-1 qsl-text-left"
          :title="`活动模板：${activityName}`"
          :aria-expanded="activityPickerOpen"
          :disabled="activityDisabled"
        >
          <span class="qsl-min-w-0 qsl-flex-1 qsl-truncate">活动：{{ activityName }}</span>
          <IconArrowRight aria-hidden="true" class="qsl-h-3 qsl-w-3 qsl-shrink-0 qsl-rotate-90" />
        </button>
        <template #popper>
          <ActivityPicker
            v-if="activityPickerOpen"
            class="qsl-entry-activity-options"
            embedded
            :callsign-id="callsignId"
            :selected-id="activityId"
            :disabled="activityDisabled"
            @select="selectActivity"
            @access-denied="emit('access-denied', $event)"
          />
        </template>
      </VDropdown>
      <select
        v-if="!contest"
        v-model="edition"
        class="qsl-entry-choice"
        aria-label="录入字段"
        :disabled="entryDisabled"
      >
        <option value="standard">标准字段</option>
        <option value="full">完整字段</option>
      </select>
      <span
        v-else
        class="qsl-self-center qsl-text-center qsl-text-xs qsl-text-gray-600 sm:qsl-text-sm"
        >竞赛字段</span
      >
      <select
        :value="timeSetting"
        class="qsl-entry-choice"
        aria-label="实时填入 UTC 日期时间"
        :disabled="entryDisabled"
        @change="emit('live-change', ($event.target as HTMLSelectElement).value === 'live')"
      >
        <option v-if="timeSetting === 'paused'" value="paused" disabled>UTC 已暂停</option>
        <option value="manual">手动 UTC</option>
        <option value="live">实时 UTC</option>
      </select>
      <select
        v-model="stackEnabled"
        class="qsl-entry-choice"
        aria-label="堆叠模式"
        :disabled="entryDisabled"
      >
        <option :value="false">堆叠关闭</option>
        <option :value="true">堆叠开启</option>
      </select>
      <span
        class="qsl-col-span-full qsl-text-xs qsl-text-gray-600 sm:qsl-text-sm"
        :title="stationCallsign || undefined"
      >
        当前呼号：<strong class="qsl-break-all qsl-text-gray-800">{{
          stationCallsign || '—'
        }}</strong>
      </span>
    </div>
    <Teleport to="body" :disabled="settingsOpen">
      <VButton
        ref="settingsToggle"
        :class="{ 'qsl-entry-settings-floating': !settingsOpen }"
        size="sm"
        :type="settingsOpen ? 'default' : 'secondary'"
        :aria-expanded="settingsOpen"
        :aria-controls="settingsOpen ? settingsId : undefined"
        :aria-label="settingsOpen ? '收起录入设置' : '展开录入设置'"
        :title="settingsOpen ? '收起录入设置' : '展开录入设置'"
        @click="toggleSettings"
      >
        <template v-if="settingsOpen" #icon>
          <IconArrowRight aria-hidden="true" class="-qsl-rotate-90" />
        </template>
        <span v-if="!settingsOpen">展开录入设置</span>
      </VButton>
    </Teleport>
  </div>
</template>

<style scoped>
.qsl-entry-settings-bar[hidden] {
  display: none;
}

.qsl-entry-settings-floating {
  @apply qsl-fixed qsl-z-20 qsl-min-h-9 qsl-whitespace-nowrap qsl-px-3 qsl-shadow-md;
  top: calc(4rem + env(safe-area-inset-top, 0px));
  right: max(1rem, env(safe-area-inset-right, 0px));
}

@media (max-width: 639px) {
  .qsl-entry-settings-floating {
    top: calc(6rem + env(safe-area-inset-top, 0px));
  }
}

.qsl-entry-choice {
  @apply qsl-h-8 qsl-w-full qsl-min-w-0 qsl-rounded qsl-border qsl-border-solid qsl-border-gray-300 qsl-bg-white qsl-px-1 qsl-text-xs qsl-text-gray-700 focus:qsl-border-gray-500 focus:qsl-outline-none disabled:qsl-opacity-50 sm:qsl-px-2 sm:qsl-text-sm;
}

select.qsl-entry-choice {
  @apply qsl-pr-3.5 sm:qsl-pr-5;
  background-position: right 0.125rem center;
  background-size: 0.875rem;
}

.qsl-entry-activity-options {
  width: min(26rem, calc(100vw - 2rem));
  max-height: min(28rem, 70vh);
  overflow-y: auto;
}
</style>
