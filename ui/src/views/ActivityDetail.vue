<script setup lang="ts">
import { Dialog, Toast, VAlert, VButton, VCard } from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  activityApi,
  contestPresetApi,
  type Activity,
  type ActivityDefaults,
  type ActivityInput,
  type ActivityMode,
  type ActivityRegularDefaults,
  type ContestPreset,
  type SharedContestPreset,
} from '../activity-api'
import type { CallsignInstance, RequestFailure } from '../api'
import { verifiedAtUtc } from '../reference-form'
import { writeFailure } from '../request-failure'
import { createSubmission } from '../submission'
import {
  configuredFieldCount,
  contestFieldLimit,
  copyContestPreset,
  emptyContestPreset,
  replaceEditableContestFields,
} from '../contest-preset-form'
import { displayInstant, displayTimeText } from '../time-display'
import { useReferenceDetail } from '../use-reference-detail'
import { useScopedRequest } from '../use-scoped-request'
import { useTimeDisplay } from '../use-time-display'
import { useUnsavedForm } from '../use-unsaved-form'
import AuditPendingNotice from '../components/AuditPendingNotice.vue'
import ActivityPresetEditor from '../components/ActivityPresetEditor.vue'
import ListPagination from '../components/ListPagination.vue'
import RequestState from '../components/RequestState.vue'
import UtcDateTimePicker from '../components/UtcDateTimePicker.vue'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const router = useRouter()
const creating = computed(() => route.name === 'QslActivityCreate')
const id = computed(() => String(route.params.activityId || ''))
const detail = useReferenceDetail(() => activityApi.get(props.instance.callsignId, id.value))
const { timeZone } = useTimeDisplay()
const saving = ref(false)
const busy = computed(() => saving.value || detail.busy.value)
const error = ref('')
const submission = createSubmission()
const canEdit = computed(() => props.instance.permissions.p02Operate && !props.instance.blocked)
const canConfigurePreset = computed(() => canEdit.value && props.instance.permissions.p02Manage)
const activityModes = [
  { label: '常规通联', value: 'REGULAR' },
  { label: '竞赛', value: 'CONTEST' },
]
const library = useScopedRequest<Awaited<ReturnType<typeof contestPresetApi.list>>>()
const starter = useScopedRequest<ContestPreset>()
const presetReady = computed(() => !creating.value || Boolean(starter.data.value))
const showingLibrary = ref(false)
const libraryPage = ref(1)
const loadLibrary = () =>
  library.run(() => contestPresetApi.list(libraryPage.value, props.instance.callsignId))
watch([showingLibrary, libraryPage], ([visible]) => {
  if (visible) void loadLibrary()
  else library.clear()
})
const candidateGroups = [
  { key: 'rigs', label: '设备候选' },
  { key: 'antennas', label: '天线候选' },
  { key: 'feedlines', label: '馈线候选' },
  { key: 'powers', label: '功率候选（W）' },
  { key: 'cities', label: '通联城市候选' },
  { key: 'gridsquares', label: '网格候选' },
] as const
type CandidateKey = (typeof candidateGroups)[number]['key']
const legacyCandidateGroups = computed(() => {
  const existing = detail.data.value
  return creating.value || !existing
    ? []
    : candidateGroups.filter(({ key }) => existing.candidates[key].length > 0)
})
const disabled = computed(
  () =>
    busy.value ||
    !canEdit.value ||
    (!creating.value &&
      (!detail.data.value || detail.data.value.deleted || detail.data.value.auditPending)),
)

type ActivityForm = Omit<
  ActivityInput,
  'defaults' | 'mode' | 'regularDefaults' | 'regularPreset' | 'contestPreset' | 'tags'
> & {
  tags: string
  defaultRows: Record<CandidateKey, string>
  mode: ActivityMode
  regularDefaults: Record<keyof ActivityRegularDefaults, string>
  regularPreset: ContestPreset
  contestPreset: ContestPreset
}

function empty(starter?: ContestPreset): ActivityForm {
  return {
    name: '',
    description: '',
    tags: '',
    startsAt: '',
    endsAt: '',
    callsignSuffix: '',
    mode: 'REGULAR',
    regularDefaults: { call: '', freq: '', band: '', mode: '' },
    regularPreset: starter ? copyContestPreset(starter) : emptyContestPreset(),
    contestPreset: starter ? copyContestPreset(starter) : emptyContestPreset(),
    candidates: { rigs: [], antennas: [], feedlines: [], powers: [], cities: [], gridsquares: [] },
    defaultRows: { rigs: '', antennas: '', feedlines: '', powers: '', cities: '', gridsquares: '' },
  }
}
const form = ref(empty())
const commonSuffixes = ['P', 'M', 'MM', 'AM', 'QRP']
const suffixOptions = [
  { label: '无后缀', value: '' },
  ...commonSuffixes.map((value) => ({ label: `/${value}`, value })),
  { label: '自定义', value: 'custom' },
]
// Keep the custom input open while the user is still entering a suffix.
const customSuffixMode = ref(false)
function suffixOption(value: string | null) {
  if (!value) return ''
  const suffix = value.replace(/^\//, '')
  return commonSuffixes.includes(suffix) ? suffix : 'custom'
}
const suffixChoice = computed({
  get: () => (customSuffixMode.value ? 'custom' : suffixOption(form.value.callsignSuffix)),
  set: (value: string) => {
    if (disabled.value) return
    customSuffixMode.value = value === 'custom'
    if (!customSuffixMode.value && value !== suffixOption(form.value.callsignSuffix))
      form.value.callsignSuffix = value
  },
})
const baseline = ref('')
const dirty = computed(() => JSON.stringify(form.value) !== baseline.value)
useUnsavedForm(dirty, busy)

function resetForm(item?: Activity) {
  form.value = item
    ? {
        name: item.name,
        description: item.description || '',
        tags: (item.tags ?? []).join('\n'),
        startsAt: item.startsAt?.replace(/Z$/, '') || '',
        endsAt: item.endsAt?.replace(/Z$/, '') || '',
        callsignSuffix: item.callsignSuffix || '',
        mode: item.mode ?? 'REGULAR',
        regularDefaults: {
          call: item.regularDefaults?.call ?? '',
          freq: item.regularDefaults?.freq ?? '',
          band: item.regularDefaults?.band ?? '',
          mode: item.regularDefaults?.mode ?? '',
        },
        regularPreset: item.regularPreset
          ? copyContestPreset(item.regularPreset)
          : emptyContestPreset(),
        contestPreset: item.contestPreset
          ? copyContestPreset(item.contestPreset)
          : emptyContestPreset(),
        defaultRows: Object.fromEntries(
          candidateGroups.map(({ key }) => {
            const index = item.candidates[key].indexOf(item.defaults[key] || '')
            return [key, item.candidates[key].length > 1 && index >= 0 ? String(index) : '']
          }),
        ) as ActivityForm['defaultRows'],
        candidates: {
          rigs: [...item.candidates.rigs],
          antennas: [...item.candidates.antennas],
          feedlines: [...item.candidates.feedlines],
          powers: [...item.candidates.powers],
          cities: [...item.candidates.cities],
          gridsquares: [...item.candidates.gridsquares],
        },
      }
    : empty()
  customSuffixMode.value = suffixOption(form.value.callsignSuffix) === 'custom'
  showingLibrary.value = false
  libraryPage.value = 1
  baseline.value = JSON.stringify(form.value)
}

function applySharedPreset(item: SharedContestPreset) {
  if (disabled.value || !canConfigurePreset.value || item.archived || item.auditPending) return
  const apply = () => {
    const next = replaceEditableContestFields(form.value.contestPreset, item.preset)
    if (configuredFieldCount(next.fields) > contestFieldLimit) {
      error.value = '预设最多可保存 48 项配置字段，请先减少字段。'
      return
    }
    form.value.contestPreset = next
    showingLibrary.value = false
  }
  if (form.value.contestPreset.fields.length === 0) apply()
  else {
    Dialog.warning({
      title: '替换当前竞赛预设？',
      description: '将共享预设复制到本活动。保存后用于后续录入。',
      confirmText: '复制到活动',
      cancelText: '取消',
      showCancel: true,
      onConfirm: apply,
    })
  }
}

function addCandidate(key: CandidateKey) {
  if (disabled.value) return
  form.value.candidates[key].push('')
}

function removeCandidate(key: CandidateKey, index: number) {
  if (disabled.value) return
  form.value.candidates[key].splice(index, 1)
  const selected = form.value.defaultRows[key]
  if (selected === String(index)) form.value.defaultRows[key] = ''
  else if (selected !== '' && Number(selected) > index)
    form.value.defaultRows[key] = String(Number(selected) - 1)
}

function setCandidate(key: CandidateKey, index: number, value: unknown) {
  if (disabled.value) return
  form.value.candidates[key][index] = value == null ? '' : String(value)
  if (!form.value.candidates[key][index].trim() && form.value.defaultRows[key] === String(index))
    form.value.defaultRows[key] = ''
}

const candidateOptions = computed(
  () =>
    Object.fromEntries(
      candidateGroups.map(({ key }) => [
        key,
        form.value.candidates[key]
          .map((value, index) => ({ label: value.trim(), value: String(index) }))
          .filter((option) => option.label),
      ]),
    ) as Record<CandidateKey, { label: string; value: string }[]>,
)
async function loadStarter() {
  const preset = await starter.run(() => contestPresetApi.starter())
  if (!preset || !creating.value) return
  const seeded = empty(preset)
  form.value.regularPreset = seeded.regularPreset
  form.value.contestPreset = seeded.contestPreset
  baseline.value = JSON.stringify(seeded)
}

async function load() {
  if (creating.value) {
    if (!starter.data.value && !starter.loading.value) await loadStarter()
    return
  }
  const item = await detail.load()
  if (item && !dirty.value) resetForm(item)
}
watch(
  [creating, id],
  async () => {
    detail.clear()
    starter.clear()
    detail.error.value = ''
    error.value = ''
    submission.reset()
    resetForm()
    await load()
  },
  { immediate: true },
)
watch(detail.failure, (value) => {
  if (value?.forbidden) emit('access-denied', value)
})

function utcTime(value: string | null, label: string) {
  try {
    return verifiedAtUtc(value || '')
  } catch (cause) {
    throw new Error(
      cause instanceof Error ? cause.message.replace(/核实时间/g, label) : `${label}无效。`,
    )
  }
}
async function save() {
  if (disabled.value || !presetReady.value) return
  error.value = ''
  if (!form.value.name.trim()) {
    error.value = '请填写活动名称。'
    return
  }
  let startsAt: string | null
  let endsAt: string | null
  try {
    startsAt = utcTime(form.value.startsAt, '开始时间')
    endsAt = utcTime(form.value.endsAt, '结束时间')
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '活动时间无效。'
    return
  }
  const normalizeCandidates = (values: string[]) =>
    values.map((value) => value.trim()).filter(Boolean)
  const candidates = {
    rigs: normalizeCandidates(form.value.candidates.rigs),
    antennas: normalizeCandidates(form.value.candidates.antennas),
    feedlines: normalizeCandidates(form.value.candidates.feedlines),
    powers: normalizeCandidates(form.value.candidates.powers),
    cities: normalizeCandidates(form.value.candidates.cities),
    gridsquares: normalizeCandidates(form.value.candidates.gridsquares),
  } satisfies ActivityInput['candidates']
  const defaults = Object.fromEntries(
    candidateGroups.map(({ key }) => {
      const row = form.value.defaultRows[key]
      return [key, row === '' ? null : form.value.candidates[key][Number(row)].trim() || null]
    }),
  ) as ActivityDefaults
  const input: ActivityInput = {
    name: form.value.name,
    defaults,
    description: form.value.description || null,
    tags: normalizeCandidates(form.value.tags.split(/\r\n?|\n/)),
    startsAt,
    endsAt,
    callsignSuffix: form.value.callsignSuffix || null,
    candidates,
    mode: form.value.mode,
    regularDefaults: form.value.mode === 'REGULAR' ? form.value.regularDefaults : undefined,
    regularPreset:
      form.value.mode === 'REGULAR' && canConfigurePreset.value
        ? copyContestPreset(form.value.regularPreset)
        : undefined,
    contestPreset:
      form.value.mode === 'CONTEST' && canConfigurePreset.value
        ? copyContestPreset(form.value.contestPreset)
        : undefined,
  }
  if (!creating.value) {
    const item = detail.data.value
    if (
      item &&
      (await detail.perform(() =>
        activityApi.update(props.instance.callsignId, item.id, { ...input, version: item.version }),
      ))
    )
      resetForm(detail.data.value)
    return
  }
  saving.value = true
  try {
    const item = await activityApi.create(props.instance.callsignId, {
      ...input,
      requestId: submission.forBody(input),
    })
    resetForm(item)
    submission.reset()
    Toast.success(item.auditPending ? '活动已保存，审计待补记。' : '活动已保存。')
    saving.value = false
    await router.replace({
      name: 'QslActivityDetail',
      params: { activityId: item.id },
      query: { callsignId: props.instance.callsignId },
    })
  } catch (cause) {
    const failure = writeFailure(cause)
    error.value = failure.message
    if (failure.forbidden) emit('access-denied', failure)
  } finally {
    saving.value = false
  }
}
function state() {
  const item = detail.data.value
  if (
    !item ||
    item.defaultActivity ||
    !props.instance.permissions.p02Manage ||
    props.instance.blocked ||
    busy.value ||
    dirty.value ||
    item.auditPending
  )
    return
  Dialog.warning({
    title: item.deleted ? '恢复活动？' : '删除活动？',
    description: `${item.name}：${item.deleted ? '恢复后可供本实例的新日志选择，候选值保留。' : '将从新日志的活动选项中隐藏。已有通联和卡片保留原内容。'}`,
    confirmText: item.deleted ? '恢复活动' : '删除',
    confirmType: item.deleted ? 'primary' : 'danger',
    cancelText: '取消',
    showCancel: true,
    onConfirm: () =>
      detail.perform(() =>
        activityApi.state(props.instance.callsignId, item.id, item.version, !item.deleted),
      ),
  })
}
</script>

<template>
  <div class="qsl-max-w-5xl qsl-space-y-4">
    <RequestState :loading="detail.loading.value" :failure="detail.failure.value" @retry="load" />
    <VAlert v-if="error" :closable="false" type="error" title="保存未完成" :description="error" />
    <VAlert
      v-if="detail.error.value"
      :closable="false"
      type="error"
      title="请核对处理结果"
      :description="detail.error.value"
      ><template #actions
        ><VButton :disabled="busy" @click="detail.refresh">重新读取并核对</VButton></template
      ></VAlert
    >
    <VAlert
      v-if="!canEdit"
      :closable="false"
      type="info"
      title="当前活动仅可查看"
      description="新增及维护活动需要本实例P02操作权限；删除和恢复需要P02管理权限。"
    />
    <template v-if="creating || detail.data.value">
      <AuditPendingNotice
        v-if="detail.data.value"
        :pending="detail.data.value.auditPending"
        :retrying="busy"
        :can-retry="instance.permissions.p02AuditRecovery && !busy"
        @retry="detail.perform(() => activityApi.retryAudit(instance.callsignId, id))"
      />
      <VCard :title="creating ? '新建活动' : detail.data.value?.name">
        <div v-if="detail.data.value" class="qsl-mb-4 qsl-space-y-2 qsl-text-xs qsl-text-gray-500">
          <p>
            {{
              detail.data.value.defaultActivity
                ? '默认活动 · 不可删除'
                : detail.data.value.mode === 'CONTEST'
                  ? '竞赛活动'
                  : '常规活动'
            }}{{ detail.data.value.deleted ? ' · 已删除' : '' }}
          </p>
          <p>
            创建人：{{ detail.data.value.createdBy }} ·
            {{ displayTimeText(displayInstant(detail.data.value.createdAt, timeZone)) }}
          </p>
          <p>
            更新人：{{ detail.data.value.updatedBy }} ·
            {{ displayTimeText(displayInstant(detail.data.value.updatedAt, timeZone)) }}
          </p>
          <p v-if="detail.data.value.startsAt">
            开始时间：{{ displayTimeText(displayInstant(detail.data.value.startsAt, timeZone)) }}
          </p>
          <p v-if="detail.data.value.endsAt">
            结束时间：{{ displayTimeText(displayInstant(detail.data.value.endsAt, timeZone)) }}
          </p>
        </div>
        <form class="qsl-space-y-4" @submit.prevent="save">
          <fieldset :disabled="disabled" class="qsl-min-w-0 qsl-space-y-4">
            <FormKit
              outer-class="!qsl-py-0"
              v-model="form.name"
              type="text"
              label="活动名称 *"
              required
              :delay="0"
            />
            <FormKit
              v-model="form.mode"
              type="select"
              label="活动类型"
              :options="activityModes"
              :disabled="disabled || !creating || !canConfigurePreset"
              :delay="0"
            />
            <FormKit
              outer-class="!qsl-py-0"
              v-model="form.description"
              type="textarea"
              label="活动说明"
              :delay="0"
            />
            <FormKit
              outer-class="!qsl-py-0"
              v-model="form.tags"
              type="textarea"
              label="自定义标签"
              help="每行一个。所属活动的通联记录会显示这些标签。"
              :delay="0"
            />
            <div class="qsl-grid qsl-gap-4 sm:qsl-grid-cols-2">
              <UtcDateTimePicker
                v-model="form.startsAt"
                label="开始时间（UTC）"
                help="选填。"
                minute-precision
              />
              <UtcDateTimePicker
                v-model="form.endsAt"
                label="结束时间（UTC）"
                help="未知时间留空。"
                minute-precision
              />
            </div>
            <div class="qsl-space-y-2">
              <p class="qsl-text-sm qsl-font-medium">我方呼号</p>
              <div class="qsl-flex qsl-items-center qsl-gap-2">
                <span class="qsl-min-w-0 qsl-break-all qsl-text-sm qsl-font-medium">{{
                  instance.callsign
                }}</span>
                <FormKit
                  outer-class="!qsl-w-40 qsl-shrink-0 !qsl-py-0"
                  label-class="qsl-sr-only"
                  v-model="suffixChoice"
                  type="select"
                  label="预填通联的我方呼号后缀"
                  :options="suffixOptions"
                  :disabled="disabled"
                  :delay="0"
                />
              </div>
              <FormKit
                v-if="suffixChoice === 'custom'"
                outer-class="!qsl-py-0"
                v-model="form.callsignSuffix"
                type="text"
                label="自定义后缀"
                help="填写后缀，例如 P 或 QRP，用于预填本次实际通联呼号。"
                :disabled="disabled"
                :delay="0"
              />
            </div>
            <section class="qsl-space-y-3">
              <div class="qsl-flex qsl-flex-wrap qsl-items-center qsl-justify-between qsl-gap-2">
                <h3 class="qsl-text-sm qsl-font-medium">
                  {{ form.mode === 'REGULAR' ? '常规通联标准字段' : '活动竞赛预设' }}
                </h3>
                <VButton
                  v-if="form.mode === 'CONTEST' && canConfigurePreset"
                  size="sm"
                  :disabled="disabled"
                  @click="showingLibrary = !showingLibrary"
                  >{{ showingLibrary ? '关闭共享库' : '从共享库选择' }}</VButton
                >
              </div>
              <div
                v-if="form.mode === 'CONTEST' && showingLibrary"
                class="qsl-space-y-2 qsl-rounded qsl-border qsl-border-gray-200 qsl-p-3"
              >
                <RequestState
                  :loading="library.loading.value"
                  :failure="library.failure.value"
                  @retry="loadLibrary"
                />
                <template v-if="library.data.value">
                  <p v-if="!library.data.value.items.length" class="qsl-text-sm qsl-text-gray-500">
                    暂无可用的共享竞赛预设。
                  </p>
                  <ul v-else class="qsl-divide-y qsl-divide-gray-100">
                    <li
                      v-for="item in library.data.value.items"
                      :key="item.id"
                      class="qsl-list-row"
                    >
                      <span>{{ item.name }}</span>
                      <VButton size="sm" @click="applySharedPreset(item)">复制到活动</VButton>
                    </li>
                  </ul>
                  <ListPagination
                    :page="libraryPage"
                    :size="20"
                    :total="library.data.value.total"
                    @change="libraryPage = $event"
                  />
                </template>
              </div>
              <RequestState
                v-if="!presetReady"
                :loading="starter.loading.value"
                :failure="starter.failure.value"
                @retry="loadStarter"
              />
              <ActivityPresetEditor
                v-else
                :key="form.mode"
                v-model="form[form.mode === 'REGULAR' ? 'regularPreset' : 'contestPreset']"
                :label="form.mode === 'REGULAR' ? '常规通联标准字段' : '竞赛预设字段'"
                :disabled="disabled || !canConfigurePreset"
              >
                <template v-if="form.mode === 'REGULAR'" #fixed-default="{ fieldKey, fieldName }">
                  <FormKit
                    v-if="fieldKey === 'MODE'"
                    v-model="form.regularDefaults.mode"
                    type="text"
                    :label="`${fieldName}默认值`"
                    label-class="qsl-sr-only"
                    outer-class="!qsl-py-0"
                    :delay="0"
                  />
                  <span v-else>—</span>
                </template>
              </ActivityPresetEditor>
            </section>
            <div v-if="legacyCandidateGroups.length" class="qsl-space-y-5">
              <section
                v-for="group in legacyCandidateGroups"
                :key="group.key"
                class="qsl-space-y-2"
              >
                <div class="qsl-flex qsl-flex-wrap qsl-items-center qsl-justify-between qsl-gap-2">
                  <h3 class="qsl-text-sm qsl-font-medium">{{ group.label }}</h3>
                  <VButton
                    type="secondary"
                    size="sm"
                    :disabled="disabled"
                    @click="addCandidate(group.key)"
                  >
                    添加候选
                  </VButton>
                </div>
                <p v-if="!form.candidates[group.key].length" class="qsl-text-xs qsl-text-gray-500">
                  未设置候选。未知值不需要补写。
                </p>
                <div
                  v-for="(candidate, index) in form.candidates[group.key]"
                  :key="index"
                  class="qsl-flex qsl-flex-wrap qsl-items-end qsl-gap-2"
                >
                  <FormKit
                    outer-class="!qsl-min-w-0 qsl-flex-1 !qsl-py-0"
                    :model-value="candidate"
                    type="text"
                    :label="`${group.label} ${index + 1}`"
                    :disabled="disabled"
                    :delay="0"
                    @update:model-value="setCandidate(group.key, index, $event)"
                  />
                  <VButton
                    type="secondary"
                    :disabled="disabled"
                    @click="removeCandidate(group.key, index)"
                  >
                    删除
                  </VButton>
                </div>
                <p
                  v-if="candidateOptions[group.key].length === 1"
                  class="qsl-text-xs qsl-text-gray-500"
                >
                  唯一候选自动作为默认：{{ candidateOptions[group.key][0]?.label }}
                </p>
                <template v-else-if="candidateOptions[group.key].length > 1">
                  <FormKit
                    outer-class="!qsl-py-0"
                    v-model="form.defaultRows[group.key]"
                    type="select"
                    :label="`${group.label}的录入默认值`"
                    :options="[
                      { label: '不指定默认（录入时手选）', value: '' },
                      ...candidateOptions[group.key],
                    ]"
                    :disabled="disabled"
                    :delay="0"
                  />
                  <p
                    v-if="form.defaultRows[group.key] === ''"
                    class="qsl-text-xs qsl-text-gray-500"
                  >
                    未指定默认，录入新通联时不会自动填写此项。
                  </p>
                </template>
              </section>
            </div>
            <VButton
              v-if="canEdit"
              type="secondary"
              :disabled="disabled || !presetReady || !dirty"
              :loading="busy"
              @click="save"
              >保存活动</VButton
            >
          </fieldset>
        </form>
        <VButton
          v-if="
            detail.data.value &&
            !detail.data.value.defaultActivity &&
            instance.permissions.p02Manage &&
            !instance.blocked
          "
          :type="detail.data.value.deleted ? 'default' : 'danger'"
          class="qsl-mt-4"
          :disabled="busy || dirty || detail.data.value.auditPending"
          @click="state"
          >{{ detail.data.value.deleted ? '人工恢复活动' : '删除活动' }}</VButton
        >
      </VCard>
    </template>
    <VButton
      :disabled="busy"
      :route="{ name: 'QslActivities', query: { callsignId: instance.callsignId } }"
      >返回活动管理</VButton
    >
  </div>
</template>
