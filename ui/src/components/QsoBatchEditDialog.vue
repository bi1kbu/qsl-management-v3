<script setup lang="ts">
import { VAlert, VButton, VModal } from '@halo-dev/components'
import { computed, onUnmounted, ref } from 'vue'
import type { CallsignInstance, Qso, RequestFailure } from '../api'
import { qsoQueryApi } from '../qso-query-api'
import { writeFailure } from '../request-failure'
import ActivityPicker from './ActivityPicker.vue'

const props = defineProps<{
  instance: CallsignInstance
  records: readonly Qso[]
  activityFilter: string
}>()
const emit = defineEmits<{
  close: []
  completed: [resolvedIds: string[]]
  'access-denied': [failure: RequestFailure]
}>()

const mode = ref<'fill' | 'activity'>('fill')
const activityId = ref('')
const activityName = ref('')
const busy = ref(false)
const finished = ref(false)
const results = ref<Array<{ qsoId: string; call: string; saved: boolean; message: string }>>([])
const savedCount = computed(() => results.value.filter((result) => result.saved).length)
const fillRoute = computed(() => ({
  name: 'QslQsoFills',
  query: {
    callsignId: props.instance.callsignId,
    ...(props.records.length
      ? { scope: 'SELECTED', qsoIds: props.records.map((qso) => qso.qsoId).join(',') }
      : props.activityFilter
        ? { scope: 'ACTIVITY', activityId: props.activityFilter }
        : {}),
  },
}))
let active = true
onUnmounted(() => {
  active = false
})

async function changeActivity() {
  if (busy.value || finished.value || !activityId.value || !props.records.length) return
  const callsignId = props.instance.callsignId
  const targetActivity = activityId.value
  busy.value = true
  try {
    for (const qso of props.records) {
      if (!active) break
      const result = { qsoId: qso.qsoId, call: qso.call || qso.qsoId }
      try {
        const updated = await qsoQueryApi.changeActivity(callsignId, qso, targetActivity)
        results.value.push({
          ...result,
          saved: true,
          message: updated.auditPending
            ? '已修改，审计待补记'
            : qso.activityId === targetActivity
              ? '已绑定该活动'
              : '已修改活动',
        })
      } catch (cause) {
        const failure = writeFailure(cause)
        results.value.push({ ...result, saved: false, message: failure.message })
        // 当前记录已不存在或版本冲突时，仍可以安全提交后续记录。
        if (failure.status !== 404 && failure.status !== 409) break
      }
    }
  } finally {
    busy.value = false
    finished.value = true
    if (active) {
      emit(
        'completed',
        results.value.filter((result) => result.saved).map((result) => result.qsoId),
      )
    }
  }
}
</script>

<template>
  <VModal
    title="批量编辑"
    :width="680"
    :mount-to-body="true"
    :layer-closable="false"
    @close="!busy && emit('close')"
  >
    <div class="qsl-space-y-4">
      <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
        <VButton
          :type="mode === 'fill' ? 'primary' : 'secondary'"
          :aria-pressed="mode === 'fill'"
          :disabled="busy"
          @click="mode = 'fill'"
          >批量补空</VButton
        >
        <VButton
          :type="mode === 'activity' ? 'primary' : 'secondary'"
          :aria-pressed="mode === 'activity'"
          :disabled="busy"
          @click="mode = 'activity'"
          >批量修改活动</VButton
        >
      </div>
      <p v-if="mode === 'fill'" class="qsl-text-sm">
        {{
          records.length
            ? `补全所选 ${records.length} 条通联中的空字段。`
            : '可按导入批次、活动或手动选择通联补全空字段。'
        }}
      </p>
      <template v-else>
        <p v-if="!records.length" class="qsl-text-sm">请先在通联记录中勾选要修改的通联。</p>
        <template v-else>
          <p class="qsl-text-sm">
            已选
            {{ records.length }}
            条通联。此次操作只更新通联的活动绑定和活动名称，已有卡片继续使用原快照。
          </p>
          <ActivityPicker
            :callsign-id="instance.callsignId"
            :selected-id="activityId"
            :selected-name="activityName"
            button-label="选择目标活动"
            title="选择目标活动"
            :disabled="busy || finished"
            @select="activityId = $event"
            @select-name="activityName = $event"
            @access-denied="emit('access-denied', $event)"
          />
          <p v-if="busy || finished" class="qsl-text-sm" role="status">
            已处理 {{ results.length }} / {{ records.length }} 条<span v-if="finished">
              · 已保存或已绑定 {{ savedCount }} 条 · 未确认
              {{ results.length - savedCount }} 条</span
            >
          </p>
          <VAlert
            v-if="finished && (results.length !== records.length || savedCount !== results.length)"
            type="warning"
            :closable="false"
            description="请按逐条结果核对未确认及未处理的通联。如需重试，请刷新后重新勾选相应记录。"
          />
          <ul
            v-if="finished"
            class="qsl-max-h-64 qsl-divide-y qsl-divide-gray-100 qsl-overflow-y-auto"
          >
            <li
              v-for="result in results"
              :key="result.qsoId"
              class="qsl-break-words qsl-py-2 qsl-text-sm"
            >
              <strong>{{ result.call }}</strong> · {{ result.message }}
              <p v-if="!result.saved" class="qsl-text-xs qsl-text-gray-500">{{ result.qsoId }}</p>
            </li>
          </ul>
        </template>
      </template>
    </div>
    <template #footer>
      <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
        <VButton v-if="mode === 'fill'" :route="fillRoute">前往补空</VButton>
        <VButton
          v-else-if="records.length && !finished"
          :disabled="!activityId || busy"
          :loading="busy"
          @click="changeActivity"
          >确认修改 {{ records.length }} 条通联</VButton
        >
        <VButton type="secondary" :disabled="busy" @click="emit('close')">关闭</VButton>
      </div>
    </template>
  </VModal>
</template>
