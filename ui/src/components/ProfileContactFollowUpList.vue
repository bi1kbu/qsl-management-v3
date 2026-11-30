<script setup lang="ts">
import { Dialog, VAlert, VButton, VEmpty } from '@halo-dev/components'
import { computed, onScopeDispose, reactive, ref, watch } from 'vue'
import {
  referenceApi,
  type BasicProfileContact,
  type ProfileContactFollowUp,
  type ProfileContactFollowUps,
} from '../reference-api'
import { requestFailure, type RequestFailure } from '../request-failure'
import ListFilterBar from './ListFilterBar.vue'
import PageSelectionHeader from './PageSelectionHeader.vue'
import RequestState from './RequestState.vue'

const props = defineProps<{
  data?: ProfileContactFollowUps
  loading: boolean
  failure?: RequestFailure
  scope: string
  currentSubject?: string
  editorBusy: boolean
  draftDirty: boolean
  qrzReady: boolean
  webBatchIntervalSeconds: number
}>()
const emit = defineEmits<{
  choose: [item: ProfileContactFollowUp]
  retry: []
  completed: []
  'session-expired': []
}>()
const running = defineModel<boolean>('running', { required: true })
const selected = ref<string[]>([])
const qrzUnavailable = reactive(new Map<string, string>())
const pageSubjects = computed(
  () =>
    props.data?.items
      .filter((item) => !item.deleted && !qrzUnavailable.has(item.subject))
      .map((item) => item.subject) ?? [],
)
const qrzWarning = ref(false)
const basicDisabled = computed(
  () =>
    !selected.value.length ||
    props.editorBusy ||
    props.draftDirty ||
    props.loading ||
    running.value ||
    Boolean(props.failure?.forbidden),
)
const results = ref<{ subject: string; message: string; saved?: boolean; profileId?: string }[]>([])
const total = ref(0)
const paused = ref(false)
const saved = computed(() => results.value.filter((result) => result.saved).length)
let active = true
let cancelWait: (() => void) | undefined
onScopeDispose(() => {
  active = false
  cancelWait?.()
})

function waitForNextQuery(seconds: number) {
  return new Promise<void>((resolve) => {
    const timer = setTimeout(() => {
      cancelWait = undefined
      resolve()
    }, seconds * 1000)
    cancelWait = () => {
      clearTimeout(timer)
      cancelWait = undefined
      resolve()
    }
  })
}

const statusLabels: Record<BasicProfileContact['status'], string> = {
  CREATED: '已建档',
  UPDATED: '已补充邮箱',
  ALREADY_HAS_EMAIL: '已有邮箱，跳过',
  DELETED: '档案已软删除，需人工恢复',
  AUDIT_PENDING: '档案审计待补记',
  NOT_ELIGIBLE: '当前已无可读取的相关通联',
  QRZ_NOT_FOUND: 'QRZ 未找到此呼号',
  NO_EMAIL: 'QRZ 未取得邮箱',
  REVIEW_REQUIRED: '未取得唯一的 QRZ 正式邮箱，请人工核对',
  WEB_SESSION_EXPIRED: 'QRZ 网页会话已过期，请更新后重试',
}

watch(
  () => props.scope,
  () => (selected.value = []),
)

function selectSubjects(subjects: string[], checked: boolean) {
  if (running.value || props.editorBusy) return
  selected.value = checked
    ? [...new Set([...selected.value, ...subjects])]
    : selected.value.filter((subject) => !subjects.includes(subject))
}

function confirmBasic() {
  if (basicDisabled.value) return
  if (!props.qrzReady) {
    qrzWarning.value = true
    return
  }
  const subjects = [...selected.value]
  Dialog.warning({
    title: `为 ${subjects.length} 个呼号批量基本建档？`,
    description: '仅使用 QRZ 档案的正式邮箱字段。找到明确的邮箱后新建档案或补充联系邮箱。',
    confirmText: '开始基本建档',
    cancelText: '取消',
    showCancel: true,
    onConfirm: () => {
      // Halo keeps the dialog open while a returned promise is pending.
      void runBasic(subjects)
    },
  })
}

async function runBasic(subjects: string[]) {
  if (!props.qrzReady || props.draftDirty || props.editorBusy || running.value) return
  running.value = true
  results.value = []
  total.value = subjects.length
  paused.value = false
  const interval = props.webBatchIntervalSeconds
  try {
    for (const [index, subject] of subjects.entries()) {
      if (active && index > 0 && interval > 0) await waitForNextQuery(interval)
      if (!active) return
      try {
        const item = await referenceApi.saveBasicProfileContact(subject)
        const saved = item.status === 'CREATED' || item.status === 'UPDATED'
        results.value.push({
          subject,
          message: item.email
            ? `${statusLabels[item.status]} · ${item.email}`
            : statusLabels[item.status],
          saved,
          profileId: item.profileId ?? undefined,
        })
        if (item.status === 'WEB_SESSION_EXPIRED') {
          emit('session-expired')
          paused.value = true
          break
        }
        if (item.status === 'QRZ_NOT_FOUND' || item.status === 'NO_EMAIL') {
          qrzUnavailable.set(subject, statusLabels[item.status])
        } else {
          qrzUnavailable.delete(subject)
        }
        selected.value = selected.value.filter((value) => value !== subject)
      } catch (error) {
        const failure = requestFailure(error)
        results.value.push({ subject, message: failure.message })
        // Credential changes, network failures and unconfirmed writes need attention before moving on.
        paused.value =
          failure.forbidden || !failure.status || failure.status === 409 || failure.status >= 500
        if (paused.value) break
        selected.value = selected.value.filter((value) => value !== subject)
      }
    }
  } finally {
    running.value = false
    if (active) emit('completed')
  }
}
</script>

<template>
  <ListFilterBar>
    <slot name="filters" />
    <template #actions>
      <span v-if="selected.length" class="qsl-self-center qsl-text-sm"
        >已选 {{ selected.length }} 条</span
      >
      <VButton v-if="selected.length" :disabled="running" @click="selected = []">取消选择</VButton>
      <VButton type="secondary" :disabled="basicDisabled" :loading="running" @click="confirmBasic"
        >批量基本建档</VButton
      >
      <VButton disabled title="正在开发">批量完整建档</VButton>
    </template>
  </ListFilterBar>
  <p v-if="selected.length && draftDirty" class="qsl-px-4 qsl-pt-3 qsl-text-sm qsl-text-gray-600">
    请先保存或放弃正在编辑的档案。
  </p>
  <div v-if="qrzWarning && !qrzReady && selected.length" class="qsl-px-4 qsl-pt-3">
    <VAlert
      :closable="false"
      type="warning"
      title="QRZ 查询尚未就绪"
      description="使用网页查询时，请在本页上方更新 QRZ 会话。使用官方 XML 时，请联系超级管理员配置凭据。"
    />
  </div>
  <div v-if="total" class="qsl-space-y-2 qsl-border-b qsl-border-gray-100 qsl-p-4">
    <p class="qsl-text-sm" role="status">
      {{ running ? '批量基本建档进行中' : '批量基本建档结果' }} · 已处理 {{ results.length }} /
      {{ total }} 条，已保存 {{ saved }} 条
    </p>
    <VAlert
      v-if="paused"
      :closable="false"
      type="warning"
      title="批量基本建档已停止"
      description="请核对表中最后一条结果。需要继续的呼号仍保留勾选。"
    />
    <ul
      v-if="results.length"
      class="qsl-max-h-56 qsl-divide-y qsl-divide-gray-100 qsl-overflow-y-auto qsl-text-sm"
    >
      <li
        v-for="result in results"
        :key="result.subject"
        class="qsl-flex qsl-flex-wrap qsl-items-center qsl-gap-2 qsl-py-1"
      >
        <strong>{{ result.subject }}</strong>
        <span class="qsl-break-all">{{ result.message }}</span>
        <VButton
          v-if="result.profileId"
          size="xs"
          :disabled="running"
          :route="{ name: 'QslSharedProfileDetail', params: { profileId: result.profileId } }"
          >档案详情</VButton
        >
      </li>
    </ul>
  </div>
  <RequestState :loading="loading" :failure="failure" @retry="emit('retry')" />
  <template v-if="data">
    <VEmpty v-if="!data.items.length" title="没有符合条件的待建档或补充呼号" />
    <div v-else class="qsl-table-scroll">
      <table class="qsl-data-table">
        <thead>
          <tr>
            <PageSelectionHeader
              :ids="pageSubjects"
              :selected="selected"
              :disabled="running || editorBusy"
              @change="(checked) => selectSubjects(pageSubjects, checked)"
            />
            <th scope="col">对方主体呼号</th>
            <th scope="col">档案状态</th>
            <th scope="col">操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="item in data.items" :key="item.subject">
            <td>
              <input
                type="checkbox"
                :aria-label="`选择 ${item.subject}`"
                :checked="selected.includes(item.subject) && !item.deleted"
                :disabled="item.deleted || running || editorBusy"
                @change="selectSubjects([item.subject], !selected.includes(item.subject))"
              />
            </td>
            <td>
              <strong class="qsl-break-all">{{ item.subject }}</strong>
            </td>
            <td>
              {{ item.deleted ? '档案已软删除' : item.profileId ? '缺少邮箱' : '未建档' }}
              <p
                v-if="!item.deleted && qrzUnavailable.has(item.subject)"
                class="qsl-mt-1 qsl-text-xs qsl-text-gray-600"
                title="本次全选会跳过，可单独勾选重查"
              >
                {{ qrzUnavailable.get(item.subject) }}
              </p>
            </td>
            <td>
              <VButton
                v-if="item.deleted && item.profileId"
                size="xs"
                :disabled="running || editorBusy"
                :route="{ name: 'QslSharedProfileDetail', params: { profileId: item.profileId } }"
                >查看软删除档案</VButton
              >
              <VButton
                v-else
                size="xs"
                :disabled="running || editorBusy || currentSubject === item.subject"
                @click="emit('choose', item)"
                >{{ item.profileId ? '补充资料' : '新建档案' }}</VButton
              >
            </td>
          </tr>
        </tbody>
      </table>
    </div>
  </template>
</template>
