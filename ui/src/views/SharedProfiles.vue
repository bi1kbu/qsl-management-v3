<script setup lang="ts">
import HeaderSearchField from '../components/HeaderSearchField.vue'
import EqslRecipientInput from '../components/EqslRecipientInput.vue'
import QrzWebSessionPanel from '../components/QrzWebSessionPanel.vue'
import PageHeaderContext from '../components/PageHeaderContext.vue'
import ListCardHeader from '../components/ListCardHeader.vue'
import ListFilterBar from '../components/ListFilterBar.vue'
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
import { referenceApi, type ProfileContactFollowUp, type SharedProfile } from '../reference-api'
import type { QrzWebSession } from '../eqsl-qrz-api'
import { writeFailure } from '../request-failure'
import { createSubmission } from '../submission'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'
import ListPagination from '../components/ListPagination.vue'
import RequestState from '../components/RequestState.vue'

const router = useRouter()
const route = useRoute()
const records = useScopedRequest<Awaited<ReturnType<typeof referenceApi.profiles>>>()
const followUps =
  useScopedRequest<Awaited<ReturnType<typeof referenceApi.profileContactFollowUps>>>()
const editing = useScopedRequest<SharedProfile>()
const initialSubject = route.query.subject
const query = ref(typeof initialSubject === 'string' ? initialSubject : '')
const appliedQuery = ref(query.value)
const deleted = ref(false)
const page = ref(1)
const creating = ref(false)
const saving = ref(false)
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
const editorBusy = computed(() => saving.value || editing.loading.value)
const profile = computed(() => editing.data.value)
const listing = computed(() => (creating.value ? followUps : records))
const listed = computed(() => listing.value.data.value)
const canEdit = computed(
  () =>
    !selected.value?.profileId ||
    (profile.value && !profile.value.deleted && !profile.value.auditPending),
)
const submission = createSubmission()
useUnsavedForm(dirty, saving)
const load = () => {
  const params = { query: appliedQuery.value, page: page.value, size: 20 }
  if (creating.value) return followUps.run(() => referenceApi.profileContactFollowUps(params))
  return records.run(() =>
    referenceApi.profiles({
      ...params,
      deleted: deleted.value,
    }),
  )
}
watch([creating, appliedQuery, deleted, page], load, { immediate: true })
function search() {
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
    query.value = ''
    appliedQuery.value = ''
    creating.value = value
  })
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
    error.value = '请填写档案主体呼号。'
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
              label="档案主体呼号 *"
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
              <HeaderSearchField
                class="qsl-filter-wide"
                v-model="query"
                label="主体呼号搜索"
                placeholder="搜索主体呼号"
              />
              <VButton type="secondary" @click="search">查询</VButton>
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
          <label class="qsl-flex qsl-items-center qsl-gap-2 qsl-text-sm"
            ><input v-model="deleted" type="checkbox" @change="page = 1" />已软删除</label
          >
        </ListFilterBar>
        <p v-else class="qsl-px-4 qsl-py-3 qsl-text-sm qsl-text-gray-600">
          汇总当前账号可读取的通联。档案联系邮箱和有效地址组均缺少邮箱的对方呼号会出现在此处。
        </p>
        <RequestState
          :loading="listing.loading.value"
          :failure="listing.failure.value"
          @retry="load"
        />
        <template v-if="creating && followUps.data.value">
          <VEmpty
            v-if="!followUps.data.value.items.length"
            title="没有符合条件的待建档或补充呼号"
          />
          <ul v-else class="qsl-divide-y qsl-divide-gray-100">
            <li v-for="item in followUps.data.value.items" :key="item.subject" class="qsl-list-row">
              <div>
                <strong class="qsl-break-all qsl-text-sm">{{ item.subject }}</strong>
                <p class="qsl-mt-1 qsl-text-xs qsl-text-gray-500">
                  {{ item.deleted ? '档案已软删除' : item.profileId ? '缺少邮箱' : '未建档' }}
                </p>
              </div>
              <VButton
                v-if="item.deleted && item.profileId"
                size="sm"
                :disabled="editorBusy"
                :route="{ name: 'QslSharedProfileDetail', params: { profileId: item.profileId } }"
                >查看软删除档案</VButton
              >
              <VButton
                v-else
                size="sm"
                :disabled="editorBusy || selected?.subject === item.subject"
                @click="chooseFollowUp(item)"
              >
                {{ item.profileId ? '补充资料' : '新建档案' }}
              </VButton>
            </li>
          </ul>
        </template>
        <template v-if="!creating && records.data.value">
          <VEmpty
            v-if="!records.data.value.items.length"
            title="没有符合条件的档案"
            message="可调整搜索或删除筛选；新增档案后可继续维护候选和地址组。"
          />
          <ul v-else class="qsl-divide-y qsl-divide-gray-100">
            <li v-for="item in records.data.value.items" :key="item.id" class="qsl-list-row">
              <div>
                <strong class="qsl-break-all qsl-text-sm">{{ item.subject }}</strong>
                <p class="qsl-mt-1 qsl-text-xs qsl-text-gray-500">
                  {{ item.deleted ? '已软删除' : '正常'
                  }}{{ item.auditPending ? ' · 审计待补记' : '' }}
                </p>
              </div>
              <VButton
                size="sm"
                :route="{ name: 'QslSharedProfileDetail', params: { profileId: item.id } }"
                >查看与维护</VButton
              >
            </li>
          </ul>
        </template>
        <template v-if="listed" #footer
          ><ListPagination
            :page="page"
            :size="listed.size"
            :total="listed.total"
            @change="(value) => (page = value)"
        /></template>
      </VCard>
    </div>
  </section>
</template>
