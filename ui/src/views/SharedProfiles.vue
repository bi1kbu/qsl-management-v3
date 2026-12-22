<script setup lang="ts">
import HeaderSearchField from '../components/HeaderSearchField.vue'
import EqslRecipientInput from '../components/EqslRecipientInput.vue'
import QrzWebSessionPanel from '../components/QrzWebSessionPanel.vue'
import PageHeaderContext from '../components/PageHeaderContext.vue'
import ListCardHeader from '../components/ListCardHeader.vue'
import ListFilterBar from '../components/ListFilterBar.vue'
import ListFilterToggle from '../components/ListFilterToggle.vue'
import ProfileContactFollowUpList from '../components/ProfileContactFollowUpList.vue'
import TableSortHeader from '../components/TableSortHeader.vue'
import {
  Dialog,
  IconBookRead,
  Toast,
  VAlert,
  VButton,
  VCard,
  VEmpty,
  VPageHeader,
} from '@halo-dev/components'
import { computed, nextTick, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  referenceApi,
  type ProfileContactFollowUp,
  type ProfileContactFollowUpStatus,
  type SharedProfile,
} from '../reference-api'
import type { QrzWebSession } from '../eqsl-qrz-api'
import { writeFailure } from '../request-failure'
import { createSubmission } from '../submission'
import type { OrderDirection } from '../table-order'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'
import ListPagination from '../components/ListPagination.vue'
import RequestState from '../components/RequestState.vue'

const router = useRouter()
const route = useRoute()
const records = useScopedRequest<Awaited<ReturnType<typeof referenceApi.profiles>>>()
const missingProfiles = useScopedRequest<number>()
const followUps =
  useScopedRequest<Awaited<ReturnType<typeof referenceApi.profileContactFollowUps>>>()
const editing = useScopedRequest<SharedProfile>()
const initialSubject = route.query.subject
const query = ref(typeof initialSubject === 'string' ? initialSubject : '')
const appliedQuery = ref(query.value)
const deleted = ref(false)
const followUpStatus = ref<ProfileContactFollowUpStatus | ''>('')
const page = ref(1)
const order = ref<OrderDirection>('ASC')
const openQrzSettings = route.query.qrz === '1'
const creating = ref(openQrzSettings)
const saving = ref(false)
const batchRunning = ref(false)
const error = ref('')
const selected = ref<ProfileContactFollowUp>()
const qrzSession = ref<QrzWebSession>()
const expiryStorageKey = 'qsl-qrz-web-expired-revision'
const expiredRevision = ref<string | null>(null)
try {
  expiredRevision.value = sessionStorage.getItem(expiryStorageKey)
} catch {
  // The current page still reports expiration when browser storage is unavailable.
}
const qrzSessionExpired = computed(() =>
  Boolean(
    qrzSession.value?.webConfigured &&
    qrzSession.value.businessRevision === expiredRevision.value &&
    expiredRevision.value,
  ),
)
const canQueryQrz = computed(() =>
  qrzSession.value?.method === 'XML'
    ? qrzSession.value.xmlAvailable
    : qrzSession.value?.webConfigured && !qrzSession.value.auditPending && !qrzSessionExpired.value,
)
function markQrzSessionExpired() {
  const revision = qrzSession.value?.businessRevision
  if (!revision) return
  expiredRevision.value = revision
  try {
    sessionStorage.setItem(expiryStorageKey, revision)
  } catch {
    // Keep the change in the currently open form.
  }
}
const emptyForm = () => ({ subject: '', note: '', email: '' })
const form = ref(emptyForm())
const editorElement = ref<HTMLFormElement>()
const baseline = ref(JSON.stringify(form.value))
const dirty = computed(() => creating.value && JSON.stringify(form.value) !== baseline.value)
const editorBusy = computed(() => saving.value || editing.loading.value || batchRunning.value)
const profile = computed(() => editing.data.value)
const listed = computed(() => (creating.value ? followUps.data.value : records.data.value))
const canEdit = computed(
  () =>
    !selected.value?.profileId ||
    (profile.value && !profile.value.deleted && !profile.value.auditPending),
)
const submission = createSubmission()
useUnsavedForm(
  dirty,
  computed(() => saving.value || batchRunning.value),
)
const load = () => {
  const params = { query: appliedQuery.value, page: page.value, size: 20 }
  if (creating.value)
    return followUps.run(() =>
      referenceApi.profileContactFollowUps({
        ...params,
        status: followUpStatus.value || undefined,
      }),
    )
  return records.run(() =>
    referenceApi.profiles({
      ...params,
      deleted: deleted.value,
      order: order.value,
    }),
  )
}
watch([creating, appliedQuery, deleted, page, followUpStatus, order], load, { immediate: true })
const loadMissingProfiles = () =>
  missingProfiles.run(async () => {
    const result = await referenceApi.profileContactFollowUps({
      query: '',
      status: 'MISSING_PROFILE',
      page: 1,
      size: 1,
    })
    return result.total
  })
watch(
  creating,
  (value) => {
    if (value) missingProfiles.clear()
    else void loadMissingProfiles()
  },
  { immediate: true },
)
function sortProfiles(direction: OrderDirection) {
  page.value = 1
  order.value = direction
}
function hasMailingAddress(item: SharedProfile) {
  return item.addresses.some(
    (address) => !address.deleted && address.recipient?.trim() && address.addressLine2?.trim(),
  )
}
function search() {
  if (batchRunning.value) return
  if (page.value === 1 && appliedQuery.value === query.value) void load()
  else {
    page.value = 1
    appliedQuery.value = query.value
  }
}
function resetForm(value = emptyForm()) {
  form.value = value
  baseline.value = JSON.stringify(value)
  submission.reset()
}
function discardDraft(action: () => void) {
  if (editorBusy.value) return
  if (!dirty.value) return action()
  Dialog.warning({
    title: '放弃尚未保存的档案资料？',
    confirmText: '放弃修改',
    cancelText: '继续填写',
    showCancel: true,
    onConfirm: action,
  })
}
function changeMode(value: boolean) {
  discardDraft(() => {
    selected.value = undefined
    qrzSession.value = undefined
    editing.clear()
    followUps.clear()
    error.value = ''
    resetForm()
    page.value = 1
    deleted.value = false
    followUpStatus.value = ''
    query.value = ''
    appliedQuery.value = ''
    creating.value = value
  })
}
async function refreshAfterBatch() {
  if (selected.value && !dirty.value) {
    selected.value = undefined
    editing.clear()
    resetForm()
  }
  const refreshed = await load()
  if (refreshed)
    page.value = Math.min(page.value, Math.max(1, Math.ceil(refreshed.total / refreshed.size)))
}
async function loadSelected() {
  const item = selected.value
  if (!item?.profileId) return
  const id = item.profileId
  const current = await editing.run(() => referenceApi.profile(id))
  if (current)
    resetForm({ subject: current.subject, note: current.note || '', email: current.email || '' })
}
function chooseFollowUp(item?: ProfileContactFollowUp) {
  discardDraft(() => {
    selected.value = item
    editing.clear()
    error.value = ''
    resetForm({ subject: item?.subject ?? '', note: '', email: '' })
    if (item?.profileId) void loadSelected()
    void nextTick(() => editorElement.value?.scrollIntoView({ block: 'start' }))
  })
}
async function save() {
  if (editorBusy.value || !canEdit.value) return
  if (!form.value.subject.trim()) {
    error.value = '请填写档案呼号。'
    return
  }
  saving.value = true
  error.value = ''
  try {
    const input = {
      subject: form.value.subject,
      note: form.value.note || null,
      email: form.value.email || null,
    }
    const existing = profile.value
    const result = existing
      ? await referenceApi.updateProfile(existing.id, {
          version: existing.version,
          note: input.note,
          email: input.email,
        })
      : await referenceApi.createProfile({ ...input, requestId: submission.forBody(input) })
    const stay = Boolean(selected.value)
    selected.value = undefined
    editing.clear()
    resetForm()
    Toast.success(result.auditPending ? '档案已保存，审计待补记。' : '档案已保存。')
    saving.value = false
    if (stay) {
      const refreshed = await load()
      if (refreshed && page.value > 1 && !refreshed.items.length) page.value--
    } else {
      await router.push({ name: 'QslSharedProfileDetail', params: { profileId: result.id } })
    }
  } catch (cause) {
    const failure = writeFailure(cause)
    error.value = failure.message
    if (failure.forbidden) {
      followUps.clear()
      followUps.failure.value = failure
      editing.clear()
    }
  } finally {
    saving.value = false
  }
}
</script>
<template>
  <section class="qsl-min-w-0">
    <VPageHeader title="呼号档案">
      <template #icon><IconBookRead /></template>
      <template #actions><PageHeaderContext scope="公共资料" /></template>
    </VPageHeader>
    <div class="qsl-space-y-4 qsl-p-4">
      <VAlert v-if="error" :closable="false" type="error" title="保存未完成" :description="error" />
      <QrzWebSessionPanel
        v-if="creating && !followUps.failure.value?.forbidden"
        :expired="qrzSessionExpired"
        :start-expanded="openQrzSettings"
        :batch-running="batchRunning"
        @change="qrzSession = $event"
      />
      <VCard
        v-if="creating && !followUps.failure.value?.forbidden"
        :title="selected?.profileId ? '补充呼号档案' : '新建呼号档案'"
      >
        <RequestState
          :loading="editing.loading.value"
          :failure="editing.failure.value"
          @retry="loadSelected"
        />
        <VAlert
          v-if="profile?.deleted || profile?.auditPending"
          :closable="false"
          type="warning"
          title="请先在档案详情处理当前状态"
          :description="
            profile.deleted ? '恢复档案后可继续补充资料。' : '补记审计后可继续补充资料。'
          "
        />
        <form ref="editorElement" class="qsl-max-w-3xl qsl-space-y-4" @submit.prevent="save">
          <fieldset :disabled="editorBusy || !canEdit" class="qsl-space-y-4">
            <FormKit
              v-model="form.subject"
              type="text"
              label="档案呼号 *"
              :readonly="Boolean(selected)"
              required
              :delay="0"
              help="填写已核对的主体；复杂斜杠呼号须人工确认，保存后不直接更换主体。"
            />
            <EqslRecipientInput
              v-if="canQueryQrz"
              :key="qrzSession?.businessRevision ?? qrzSession?.method"
              v-model="form.email"
              :method="qrzSession?.method"
              :callsign="form.subject || null"
              label="联系邮箱"
              :disabled="editorBusy || !canEdit"
              @session-expired="markQrzSessionExpired"
            />
            <FormKit v-else v-model="form.email" type="email" label="联系邮箱" :delay="0" />
            <FormKit
              v-model="form.note"
              type="textarea"
              label="共享说明"
              :delay="0"
              help="仅填写允许全站操作员查看的公共资料，不粘贴私有通联备注。"
            />
          </fieldset>
          <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
            <VButton
              type="secondary"
              :loading="saving"
              :disabled="editorBusy || !canEdit || (Boolean(profile) && !dirty)"
              @click="save"
              >保存档案</VButton
            >
            <VButton v-if="selected" :disabled="editorBusy" @click="chooseFollowUp()"
              >手工新建</VButton
            >
            <VButton
              v-if="profile"
              :route="{ name: 'QslSharedProfileDetail', params: { profileId: profile.id } }"
              :disabled="editorBusy"
              >档案详情</VButton
            >
          </div>
        </form>
      </VCard>

      <VCard :body-class="['!qsl-p-0']">
        <template #header>
          <ListCardHeader :title="creating ? '待建档/补充列表' : '档案列表'">
            <form class="qsl-list-toolbar" @submit.prevent="search">
              <ListFilterToggle v-if="!creating" v-model:active="deleted" @update:active="page = 1"
                >已删除</ListFilterToggle
              >
              <HeaderSearchField
                class="qsl-filter-wide"
                v-model="query"
                label="呼号搜索"
                placeholder="搜索呼号"
                :disabled="batchRunning"
              />
              <VButton type="secondary" :disabled="batchRunning" @click="search">查询</VButton>
              <VButton v-if="creating" :disabled="editorBusy" @click="changeMode(false)"
                >返回档案列表</VButton
              >
              <VButton
                v-else-if="!records.failure.value?.forbidden"
                :disabled="saving"
                @click="changeMode(true)"
                >新建档案</VButton
              >
            </form>
          </ListCardHeader>
        </template>
        <ListFilterBar v-if="!creating">
          <p
            v-if="missingProfiles.data.value !== undefined"
            class="qsl-text-sm qsl-text-gray-600"
            role="status"
          >
            还有共 {{ missingProfiles.data.value }} 个呼号未建立呼号档案
          </p>
          <VButton
            v-else-if="missingProfiles.failure.value && !records.failure.value?.forbidden"
            size="sm"
            @click="loadMissingProfiles"
            >缺档数量读取失败，重试</VButton
          >
        </ListFilterBar>
        <RequestState
          v-if="!creating"
          :loading="records.loading.value"
          :failure="records.failure.value"
          @retry="load"
        />
        <ProfileContactFollowUpList
          v-else
          v-model:running="batchRunning"
          :data="followUps.data.value"
          :loading="followUps.loading.value"
          :failure="followUps.failure.value"
          :scope="JSON.stringify([appliedQuery, followUpStatus])"
          :current-subject="selected?.subject"
          :editor-busy="editorBusy"
          :draft-dirty="dirty"
          :qrz-ready="Boolean(canQueryQrz)"
          :qrz-method="qrzSession?.method"
          :web-batch-interval-seconds="
            qrzSession?.method === 'WEB' ? qrzSession.batchIntervalSeconds : 0
          "
          @choose="chooseFollowUp"
          @retry="load"
          @completed="refreshAfterBatch"
          @session-expired="markQrzSessionExpired"
        >
          <template #filters>
            <FormKit
              v-model="followUpStatus"
              type="select"
              label="档案状态"
              :options="[
                { value: '', label: '全部状态' },
                { value: 'MISSING_PROFILE', label: '未建档' },
                { value: 'MISSING_EMAIL', label: '缺少邮箱' },
                { value: 'MISSING_ADDRESS', label: '缺少地址' },
                { value: 'DELETED', label: '档案已删除' },
              ]"
              :disabled="batchRunning"
              :delay="0"
              @input="page = 1"
            />
          </template>
        </ProfileContactFollowUpList>
        <template v-if="!creating && records.data.value">
          <VEmpty
            v-if="!records.data.value.items.length"
            title="没有符合条件的档案"
            message="可调整搜索或删除筛选；新增档案后可继续维护候选和地址组。"
          />
          <div v-else class="qsl-table-scroll">
            <table class="qsl-data-table qsl-data-table-compact">
              <thead>
                <tr>
                  <TableSortHeader label="呼号" :direction="order" @sort="sortProfiles" />
                  <th scope="col">联系邮箱</th>
                  <th scope="col" class="qsl-whitespace-nowrap">通信地址状态</th>
                  <th scope="col" class="qsl-whitespace-nowrap">档案状态</th>
                  <th scope="col">操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="item in records.data.value.items" :key="item.id">
                  <td class="qsl-break-words">
                    <strong>{{ item.subject }}</strong>
                  </td>
                  <td class="qsl-break-all">{{ item.email?.trim() || '缺少电子邮箱' }}</td>
                  <td class="qsl-whitespace-nowrap">
                    <span v-if="hasMailingAddress(item)">通信地址正常</span>
                    <span v-else class="qsl-text-amber-700">缺少通信地址</span>
                  </td>
                  <td class="qsl-whitespace-nowrap">
                    {{ item.deleted ? '已删除' : '正常' }}
                    <p v-if="item.auditPending" class="qsl-text-xs qsl-text-amber-700">
                      审计待补记
                    </p>
                  </td>
                  <td>
                    <VButton
                      size="xs"
                      class="qsl-whitespace-nowrap"
                      :route="{ name: 'QslSharedProfileDetail', params: { profileId: item.id } }"
                      >查看与维护</VButton
                    >
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </template>
        <template v-if="listed" #footer
          ><ListPagination
            :page="page"
            :size="listed.size"
            :total="listed.total"
            :disabled="batchRunning"
            @change="(value) => (page = value)"
        /></template>
      </VCard>
    </div>
  </section>
</template>
