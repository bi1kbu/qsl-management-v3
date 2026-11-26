<script setup lang="ts">
import { IconBookRead, VAlert, VButton, VCard, VEmpty, VPageHeader } from '@halo-dev/components'
import { computed, onMounted, ref } from 'vue'
import {
  selfProfileApi,
  selfWriteUnknown,
  claimStates,
  type ClaimApply,
  type ClaimView,
  type SelfProfile,
} from '../self-profile-api'
import { writeFailure } from '../request-failure'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'
import ListCardHeader from '../components/ListCardHeader.vue'
import ListPagination from '../components/ListPagination.vue'
import RequestState from '../components/RequestState.vue'
import SelfProfileEditor from '../components/SelfProfileEditor.vue'

const records = useScopedRequest<Awaited<ReturnType<typeof selfProfileApi.claims>>>()
const settings = useScopedRequest<Awaited<ReturnType<typeof selfProfileApi.settings>>>()
const detail = useScopedRequest<{ claim: ClaimView; profile?: SelfProfile }>()
const page = ref(1)
const selectedId = ref<string>()
const editor = ref<InstanceType<typeof SelfProfileEditor>>()
function setEditor(value: unknown) {
  editor.value = value as InstanceType<typeof SelfProfileEditor> | undefined
}
const creating = ref(false)
const saving = ref(false)
const error = ref('')
const form = ref({ subject: '', reason: '' })
const pending = ref<ClaimApply>()
const dirty = computed(
  () => !!pending.value || (creating.value && !!(form.value.subject || form.value.reason)),
)
useUnsavedForm(dirty, saving)
const load = () => records.run(() => selfProfileApi.claims(page.value))
let canAutoOpen = true
async function loadWithDefault() {
  const selection = (await load())?.soleMaintainable
  if (!canAutoOpen || !selection) return
  if (selection.page !== page.value) {
    page.value = selection.page
    if (!(await load())) {
      if (canAutoOpen) page.value = 1
      return
    }
  }
  if (
    canAutoOpen &&
    records.data.value?.items.some((item) => item.claimId === selection.claimId && item.canMaintain)
  )
    await open(selection.claimId)
}
async function close() {
  if (saving.value || (editor.value && !(await editor.value.close()))) return false
  selectedId.value = undefined
  detail.clear()
  return true
}
async function open(id: string) {
  canAutoOpen = false
  const closing = selectedId.value === id
  if (!(await close()) || closing) return
  selectedId.value = id
  await detail.run(async () => {
    const claim = await selfProfileApi.claim(id)
    return { claim, profile: claim.canMaintain ? await selfProfileApi.profile(id) : undefined }
  })
}
async function changePage(value: number) {
  canAutoOpen = false
  if (await close()) {
    page.value = value
    await load()
  }
}
async function begin() {
  canAutoOpen = false
  if (await close()) creating.value = true
}
async function apply() {
  if (saving.value) return
  if (!pending.value && !form.value.subject.trim()) {
    error.value = '请填写要认领的主体呼号。'
    return
  }
  pending.value ??= {
    requestId: crypto.randomUUID(),
    subject: form.value.subject,
    reason: form.value.reason || null,
  }
  saving.value = true
  error.value = ''
  try {
    const result = await selfProfileApi.apply(pending.value)
    pending.value = undefined
    form.value = { subject: '', reason: '' }
    creating.value = false
    saving.value = false
    await load()
    await open(result.claimId)
  } catch (cause) {
    error.value = writeFailure(cause).message
    if (!selfWriteUnknown(cause)) pending.value = undefined
  } finally {
    saving.value = false
  }
}
async function retryClaim() {
  if (saving.value || !selectedId.value) return
  saving.value = true
  error.value = ''
  try {
    await selfProfileApi.retryClaim(selectedId.value)
    const id = selectedId.value
    saving.value = false
    await close()
    await open(id)
    await load()
  } catch (cause) {
    error.value = writeFailure(cause).message
  } finally {
    saving.value = false
  }
}
function mailLink(claim: ClaimView) {
  return `mailto:${encodeURIComponent(claim.reviewEmail || '')}?subject=${encodeURIComponent(claim.mailSubject)}`
}
onMounted(() => {
  void loadWithDefault()
  void settings.run(selfProfileApi.settings)
})
</script>
<template>
  <section class="qsl-min-w-0">
    <VPageHeader title="我的呼号"
      ><template #icon><IconBookRead /></template
    ></VPageHeader>
    <div class="qsl-space-y-4 qsl-p-4">
      <p class="qsl-text-sm qsl-text-gray-500">
        申请认领后，由管理员核实材料。一个账号可认领多个呼号，每个呼号同时仅能由一个账号维护。
      </p>
      <VAlert v-if="error" :closable="false" type="error" title="操作未完成" :description="error" />
      <VCard v-if="creating" title="申请认领呼号">
        <RequestState
          :loading="settings.loading.value"
          :failure="settings.failure.value"
          @retry="settings.run(selfProfileApi.settings)"
        />
        <p v-if="settings.data.value && !settings.data.value.configured" class="qsl-text-sm">
          站点尚未设置审核邮箱，请联系管理员。
        </p>
        <form class="qsl-max-w-3xl qsl-space-y-4" @submit.prevent="apply">
          <fieldset :disabled="saving || !!pending" class="qsl-space-y-4">
            <FormKit
              v-model="form.subject"
              type="text"
              label="主体呼号 *"
              help="填写执照对应的主体呼号，不包含便携等斜杠后缀。"
              :delay="0"
            />
            <FormKit
              v-model="form.reason"
              type="textarea"
              label="申请说明"
              help="请勿在此粘贴证件内容；材料由本人通过邮件发送。"
              :delay="0"
            />
          </fieldset>
          <p v-if="pending" class="qsl-text-sm">
            上次提交结果待核对。可使用原申请重试，避免生成重复申请。
          </p>
          <VButton
            type="secondary"
            :loading="saving"
            :disabled="saving || (!pending && !settings.data.value?.configured)"
            @click="apply"
            >{{ pending ? '重试原申请' : '提交认领申请' }}</VButton
          >
        </form>
      </VCard>
      <VCard :body-class="['!qsl-p-0']">
        <template #header
          ><ListCardHeader title="认领记录"
            ><div class="qsl-list-toolbar">
              <VButton :disabled="saving" @click="loadWithDefault">刷新记录</VButton
              ><VButton type="secondary" :disabled="saving || !!pending" @click="begin"
                >新增认领</VButton
              >
            </div></ListCardHeader
          ></template
        >
        <RequestState
          :loading="records.loading.value"
          :failure="records.failure.value"
          @retry="loadWithDefault"
        />
        <VEmpty
          v-if="records.data.value && !records.data.value.items.length"
          title="尚无认领申请"
          message="提交申请后，按申请中的邮箱和标题自行发送核实材料。"
        />
        <ul v-if="records.data.value" class="qsl-divide-y qsl-divide-gray-100">
          <li v-for="item in records.data.value.items" :key="item.claimId">
            <div class="qsl-list-row">
              <div>
                <strong class="qsl-text-sm">{{ item.subject }}</strong>
                <p class="qsl-text-xs qsl-text-gray-500">
                  {{ claimStates[item.state] }}{{ item.auditPending ? ' · 审计待补记' : '' }}
                </p>
              </div>
              <VButton size="sm" :disabled="saving" @click="open(item.claimId)">{{
                selectedId === item.claimId ? '收起' : '查看'
              }}</VButton>
            </div>
            <div v-if="selectedId === item.claimId" class="qsl-space-y-4 qsl-p-4">
              <RequestState
                :loading="detail.loading.value"
                :failure="detail.failure.value"
                @retry="
                  async () => {
                    await close()
                    await open(item.claimId)
                  }
                "
              />
              <template v-if="detail.data.value">
                <p class="qsl-text-sm">
                  {{ claimStates[detail.data.value.claim.state] }} · 申请编号：{{ item.claimId }}
                </p>
                <p
                  v-if="detail.data.value.claim.reviewReason"
                  class="qsl-whitespace-pre-wrap qsl-text-sm"
                >
                  审核说明：{{ detail.data.value.claim.reviewReason }}
                </p>
                <div
                  v-if="detail.data.value.claim.state === 'PENDING'"
                  class="qsl-space-y-2 qsl-text-sm"
                >
                  <p>
                    请使用本人的邮件渠道，将操作证、执照等核实材料发送至审核邮箱。本站不上传或保存证件文件。
                  </p>
                  <p class="qsl-break-all">
                    审核邮箱：{{ detail.data.value.claim.reviewEmail || '尚未配置，请联系管理员' }}
                  </p>
                  <p class="qsl-break-all">邮件标题：{{ detail.data.value.claim.mailSubject }}</p>
                  <a
                    v-if="detail.data.value.claim.reviewEmail"
                    :href="mailLink(detail.data.value.claim)"
                    class="qsl-text-primary"
                    >打开邮件客户端</a
                  >
                  <VButton
                    v-if="detail.data.value.claim.auditPending"
                    :disabled="saving"
                    @click="retryClaim"
                    >补记申请审计</VButton
                  >
                </div>
                <p
                  v-if="
                    detail.data.value.claim.state === 'APPROVED' &&
                    !detail.data.value.claim.canMaintain
                  "
                  class="qsl-text-sm"
                >
                  审核审计待完成或档案当前不可用，请联系管理员核对。
                </p>
                <SelfProfileEditor
                  v-if="detail.data.value.profile"
                  :key="item.claimId"
                  :ref="setEditor"
                  :initial="detail.data.value.profile"
                />
              </template>
            </div>
          </li>
        </ul>
        <template v-if="records.data.value" #footer
          ><ListPagination
            :page="page"
            :size="20"
            :total="records.data.value.total"
            @change="changePage"
        /></template>
      </VCard>
    </div>
  </section>
</template>
