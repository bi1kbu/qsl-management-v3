<script setup lang="ts">
import HeaderSearchField from '../components/HeaderSearchField.vue'
import PageHeaderContext from '../components/PageHeaderContext.vue'
import ListCardHeader from '../components/ListCardHeader.vue'
import ListFilterBar from '../components/ListFilterBar.vue'
import {
  IconBookRead,
  Toast,
  VAlert,
  VButton,
  VCard,
  VEmpty,
  VPageHeader,
  VTabbar,
} from '@halo-dev/components'
import { computed, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { api } from '../api'
import ProfileClaimReviews from '../components/ProfileClaimReviews.vue'
import { referenceApi } from '../reference-api'
import { writeFailure } from '../request-failure'
import { createSubmission } from '../submission'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'
import ListPagination from '../components/ListPagination.vue'
import RequestState from '../components/RequestState.vue'

const router = useRouter()
const capabilities = useScopedRequest<Awaited<ReturnType<typeof api.instances>>>()
const tab = ref('profiles')
const reviews = ref<InstanceType<typeof ProfileClaimReviews>>()
const canReview = computed(() => capabilities.data.value?.canCreate === true)
async function changeTab(value: string | number) {
  if ((value !== 'profiles' && value !== 'claims') || value === tab.value || saving.value) return
  if (value === 'claims' && !canReview.value) return
  if (dirty.value) {
    error.value = '请先完成当前新建档案，再切换审核页签。'
    return
  }
  if (tab.value === 'claims' && reviews.value && !(await reviews.value.close())) return
  tab.value = value
}
function reviewDenied() {
  capabilities.clear()
  tab.value = 'profiles'
}
onMounted(() => capabilities.run(api.instances))
const records = useScopedRequest<Awaited<ReturnType<typeof referenceApi.profiles>>>()
const query = ref('')
const appliedQuery = ref('')
const deleted = ref(false)
const page = ref(1)
const creating = ref(false)
const saving = ref(false)
const error = ref('')
const form = ref({ subject: '', note: '', email: '' })
const dirty = computed(() => creating.value && Object.values(form.value).some(Boolean))
const submission = createSubmission()
useUnsavedForm(dirty, saving)
const load = () =>
  records.run(() =>
    referenceApi.profiles({
      query: appliedQuery.value,
      deleted: deleted.value,
      page: page.value,
      size: 20,
    }),
  )
watch([appliedQuery, deleted, page], load, { immediate: true })
function search() {
  page.value = 1
  appliedQuery.value = query.value
  void load()
}
async function save() {
  if (saving.value) return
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
    const result = await referenceApi.createProfile({
      ...input,
      requestId: submission.forBody(input),
    })
    form.value = { subject: '', note: '', email: '' }
    creating.value = false
    submission.reset()
    Toast.success(result.auditPending ? '档案已保存，审计待补记。' : '档案已保存。')
    saving.value = false
    await router.push({ name: 'QslSharedProfileDetail', params: { profileId: result.id } })
  } catch (cause) {
    const failure = writeFailure(cause)
    error.value = failure.message
    if (failure.forbidden) {
      records.clear()
      records.failure.value = failure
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
      <RequestState
        :loading="capabilities.loading.value"
        :failure="capabilities.failure.value"
        @retry="capabilities.run(api.instances)"
      />
      <VTabbar
        v-if="canReview"
        :active-id="tab"
        :items="[
          { id: 'profiles', label: '呼号档案' },
          { id: 'claims', label: '认领审核' },
        ]"
        @change="changeTab"
      />
      <ProfileClaimReviews
        v-if="canReview && tab === 'claims'"
        ref="reviews"
        :superuser="capabilities.data.value?.canManageSiteGovernance === true"
        @denied="reviewDenied"
      />
      <template v-if="tab === 'profiles'">
        <VAlert
          v-if="error"
          :closable="false"
          type="error"
          title="保存未完成"
          :description="error"
        />
        <VCard v-if="creating && !records.failure.value?.forbidden" title="新建呼号档案">
          <form class="qsl-max-w-3xl qsl-space-y-4" @submit.prevent="save">
            <fieldset :disabled="saving" class="qsl-space-y-4">
              <FormKit
                v-model="form.subject"
                type="text"
                label="档案主体呼号 *"
                required
                :delay="0"
                help="填写已核对的主体；复杂斜杠呼号须人工确认，保存后不直接更换主体。"
              />
              <FormKit v-model="form.email" type="email" label="联系邮箱" :delay="0" />
              <FormKit
                v-model="form.note"
                type="textarea"
                label="共享说明"
                :delay="0"
                help="仅填写允许全站操作员查看的公共资料，不粘贴私有通联备注。"
              />
            </fieldset>
            <VButton type="secondary" :loading="saving" :disabled="saving" @click="save"
              >保存档案</VButton
            >
          </form>
        </VCard>

        <VCard :body-class="['!qsl-p-0']">
          <template #header>
            <ListCardHeader title="档案列表">
              <form class="qsl-list-toolbar" @submit.prevent="search">
                <HeaderSearchField
                  class="qsl-filter-wide"
                  v-model="query"
                  label="主体呼号搜索"
                  placeholder="搜索主体呼号"
                />
                <VButton type="secondary" @click="search">查询</VButton>
                <VButton
                  v-if="!records.failure.value?.forbidden"
                  :disabled="saving"
                  @click="creating = true"
                  >新建档案</VButton
                >
              </form>
            </ListCardHeader>
          </template>
          <ListFilterBar>
            <label class="qsl-flex qsl-items-center qsl-gap-2 qsl-text-sm"
              ><input v-model="deleted" type="checkbox" @change="page = 1" />已软删除</label
            >
          </ListFilterBar>
          <RequestState
            :loading="records.loading.value"
            :failure="records.failure.value"
            @retry="load"
          />
          <template v-if="records.data.value">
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
          <template v-if="records.data.value" #footer
            ><ListPagination
              :page="page"
              :size="records.data.value.size"
              :total="records.data.value.total"
              @change="(value) => (page = value)"
          /></template>
        </VCard>
      </template>
    </div>
  </section>
</template>
