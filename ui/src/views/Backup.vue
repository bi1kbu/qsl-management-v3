<script setup lang="ts">
import { Dialog, VAlert, VButton, VCard, VEmpty, VPageHeader } from '@halo-dev/components'
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { requestFailure } from '../request-failure'
import { backupApi, type BackupDetail, type BackupJob, type BackupList } from '../backup-api'
import PageHeaderContext from '../components/PageHeaderContext.vue'
import ListFilterBar from '../components/ListFilterBar.vue'
import ListDisclosure from '../components/ListDisclosure.vue'
import { useListExpansion } from '../use-list-expansion'
import { displayInstant, displayTimeText } from '../time-display'
import { useTimeDisplay } from '../use-time-display'

const { timeZone } = useTimeDisplay()

function formatTime(value: string | undefined) {
  return value ? displayTimeText(displayInstant(value, timeZone.value)) : '未知'
}

function formatSize(bytes: number) {
  if (bytes < 1024) return `${bytes} 字节`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(2)} KiB`
  return `${(bytes / (1024 * 1024)).toFixed(2)} MiB`
}

const list = ref<BackupList>()
const detail = ref<BackupDetail>()
const loading = ref(false)
const busy = ref(false)
const listError = ref('')
const actionError = ref('')
const file = ref<File>()
const policyName = ref('')
const confirmMissingFiles = ref(false)
const confirmRestore = ref(false)
const maxSize = 1024 * 1024 * 1024
const preview = computed(() => detail.value?.preview)
const { expandedId, toggle } = useListExpansion(preview)
let timer: ReturnType<typeof setInterval> | undefined

function describeError(error: unknown) {
  const failure = requestFailure(error)
  if (failure.status === 401) return '登录已失效，请重新登录后再试。'
  if (failure.status === 403) return '当前账号无权访问备份与恢复，请使用超级管理员账号。'
  return failure.message
}

async function load(quiet = false) {
  if (!quiet) loading.value = true
  try {
    list.value = await backupApi.list()
    listError.value = ''
  } catch (error) {
    listError.value = describeError(error)
    const status = requestFailure(error).status
    if (status === 401 || status === 403) {
      list.value = undefined
      detail.value = undefined
    }
  } finally {
    loading.value = false
  }
}

async function showDetail(id: string) {
  busy.value = true
  actionError.value = ''
  detail.value = undefined
  confirmMissingFiles.value = false
  confirmRestore.value = false
  try {
    detail.value = await backupApi.get(id)
  } catch (error) {
    actionError.value = describeError(error)
  } finally {
    busy.value = false
  }
}

async function perform(operation: () => Promise<BackupJob>, showPreview = false) {
  busy.value = true
  actionError.value = ''
  try {
    const job = await operation()
    if (showPreview) {
      detail.value = await backupApi.get(job.id)
      confirmMissingFiles.value = false
      confirmRestore.value = false
    } else {
      detail.value = undefined
    }
    await load(true)
  } catch (error) {
    actionError.value = `${describeError(error)} 请重新读取任务及预检结果，核对实际状态。`
    if (showPreview || detail.value) detail.value = undefined
    await load(true)
  } finally {
    busy.value = false
  }
}

function chooseFile(event: Event) {
  file.value = (event.target as HTMLInputElement).files?.[0]
  actionError.value = ''
}

function upload() {
  if (!file.value || !policyName.value) {
    actionError.value = '请选择 ZIP 备份文件和目标本地附件策略。'
    return
  }
  if (file.value.size > maxSize) {
    actionError.value = '备份 ZIP 不能超过 1 GiB。'
    return
  }
  const selected = file.value
  void perform(() => backupApi.upload(selected, policyName.value), true)
}

function restore() {
  if (!detail.value || !preview.value || !confirmRestore.value) return
  if (preview.value.missingAttachments.length && !confirmMissingFiles.value) return
  const { job } = detail.value
  const detachAccounts = preview.value.detachAccounts
  void perform(() => backupApi.restore(job.id, detachAccounts, confirmMissingFiles.value))
}

function clean(job: BackupJob) {
  Dialog.warning({
    title: '确定清理此任务的备份文件？',
    description: '任务结果将保留，文件清理后不能下载或用于恢复。',
    confirmText: '确认清理文件',
    confirmType: 'danger',
    cancelText: '取消',
    showCancel: true,
    onConfirm: () => perform(() => backupApi.clean(job.id)),
  })
}

const states: Record<BackupJob['state'], string> = {
  PREPARING: '准备中',
  READY: '可用',
  RESTORING: '恢复中',
  PAUSED: '已暂停',
  COMPLETED: '已完成',
  FAILED: '失败',
  CLEANED: '文件已清理',
}

onMounted(() => {
  void load()
  timer = setInterval(() => {
    if (
      !busy.value &&
      list.value?.jobs.some((job) => ['PREPARING', 'RESTORING'].includes(job.state))
    ) {
      void load(true)
    }
  }, 5000)
})
onUnmounted(() => {
  if (timer) clearInterval(timer)
})
</script>

<template>
  <section class="qsl-min-w-0">
    <VPageHeader title="备份与恢复">
      <template #actions><PageHeaderContext scope="全站" /></template>
    </VPageHeader>
    <div class="qsl-mx-auto qsl-max-w-6xl qsl-space-y-4 qsl-p-4">
      <VAlert v-if="list?.maintaining" :closable="false" type="warning" title="QSL 正在维护">
        <template #description
          >QSL 业务暂时只能查看，后台任务也已暂停。恢复完成并核对通过后即可继续办理。</template
        >
      </VAlert>
      <VAlert
        v-if="listError"
        :closable="false"
        type="error"
        title="读取任务失败"
        :description="listError"
      >
        <template #actions><VButton @click="load()">重新读取</VButton></template>
      </VAlert>
      <VAlert
        v-if="actionError"
        :closable="false"
        type="error"
        title="操作未确认"
        :description="actionError"
      />
      <VCard title="完整备份">
        <div class="qsl-space-y-3 qsl-text-sm qsl-text-gray-600">
          <p>备份全部 QSL 数据和可读取的附件。备份期间，QSL 业务暂时只能查看。</p>
          <p>
            备份含历史链接和附件；已登记统计计划时，还包含本站统计身份及专用凭据，请妥善保存。ZIP
            与解压内容各不超过 1 GiB；文件需手动清理，没有自动过期或定时备份。
          </p>
          <VButton
            type="primary"
            :disabled="busy || loading || !list"
            @click="perform(() => backupApi.start())"
            >开始备份</VButton
          >
        </div>
      </VCard>
      <VCard title="恢复备份">
        <div class="qsl-space-y-3 qsl-text-sm qsl-text-gray-600">
          <p>只能恢复到没有 QSL 数据的目标。先上传 ZIP 并预检，确认后才开始恢复。</p>
          <p>
            恢复附件归本次执行的超级管理员所有，使用目标已有的本地附件策略，不修改宿主配置。未完成的业务任务仍按原身份处理。
          </p>
          <label class="qsl-block"
            >备份文件（ZIP，最大 1 GiB）<input
              class="qsl-mt-1 qsl-block qsl-max-w-full"
              type="file"
              accept=".zip,application/zip"
              :disabled="busy"
              @change="chooseFile"
          /></label>
          <label class="qsl-block"
            >目标本地附件策略
            <select
              v-model="policyName"
              class="qsl-mt-1 qsl-block qsl-max-w-full qsl-rounded qsl-border qsl-border-gray-300 qsl-p-2 sm:qsl-ml-2 sm:qsl-mt-0 sm:qsl-inline-block"
              :disabled="busy"
            >
              <option value="">请选择</option>
              <option v-for="policy in list?.policies" :key="policy.name" :value="policy.name">
                {{ policy.displayName }}
              </option>
            </select>
          </label>
          <p v-if="list && !list.policies.length">没有可用的本地附件策略，请先在 Halo 中配置。</p>
          <VButton :disabled="busy || !list || !file || !policyName" @click="upload"
            >上传并预检</VButton
          >
        </div>
      </VCard>
      <VCard
        v-if="detail?.preview && detail.job.kind === 'RESTORE' && detail.job.state === 'READY'"
        title="恢复预检"
      >
        <div class="qsl-space-y-3 qsl-text-sm qsl-text-gray-700">
          <p>
            任务 {{ detail.job.id }} · {{ detail.preview.recordCount }} 条记录 ·
            {{ detail.preview.fileCount }} 个附件
          </p>
          <p v-if="detail.preview.detachAccounts">
            至少一个实例所有者或共享授权账号身份不一致，本包的实例所有者和共享授权绑定将解除，恢复后需要重新接续。
          </p>
          <p v-else>实例所有者和共享授权账号身份匹配，将保留这些绑定；访问仍按当前角色校验。</p>
          <div v-if="detail.preview.accounts.length">
            <p class="qsl-font-medium">实例所有者与共享授权账号核对</p>
            <ul class="qsl-list-disc qsl-pl-5">
              <li
                v-for="account in detail.preview.accounts"
                :key="account.username"
                class="qsl-break-all"
              >
                {{ account.username }}：{{ account.matches ? '匹配' : '不匹配' }}（原创建时间：<span
                  :title="account.sourceCreatedAt"
                  >{{ formatTime(account.sourceCreatedAt) }}</span
                >；当前：<span :title="account.currentCreatedAt">{{
                  formatTime(account.currentCreatedAt)
                }}</span
                >）
                <ListDisclosure
                  v-if="!account.matches"
                  :open="expandedId === account.username"
                  label="查看完整原始时间"
                  @toggle="toggle(account.username)"
                >
                  <p>
                    原：{{ account.sourceCreatedAt || '未知' }}；当前：{{
                      account.currentCreatedAt || '未知'
                    }}
                  </p>
                </ListDisclosure>
              </li>
            </ul>
          </div>
          <div v-if="detail.preview.profileClaims.length" class="qsl-space-y-2">
            <p class="qsl-font-medium">本人呼号认领核对</p>
            <p>
              认领逐项处理：账号身份匹配时保留，不匹配时解除该项认领，用户须重新申请。此结果不改变上方实例所有者及共享授权的处理方式；账号停用时仍不能维护本人资料。
            </p>
            <ul class="qsl-list-disc qsl-pl-5">
              <li
                v-for="claim in detail.preview.profileClaims"
                :key="claim.claimId"
                class="qsl-break-all"
              >
                {{ claim.subject }} · {{ claim.account.username }}：{{
                  claim.account.matches ? '匹配，保留认领' : '不匹配，解除认领并重新申请'
                }}
                <ListDisclosure
                  :open="expandedId === `claim:${claim.claimId}`"
                  label="查看账号创建身份"
                  @toggle="toggle(`claim:${claim.claimId}`)"
                >
                  <p>申请编号：{{ claim.claimId }}</p>
                  <p>
                    备份身份：{{ claim.account.sourceCreatedAt || '未知' }}；当前身份：{{
                      claim.account.currentCreatedAt || '不存在或未知'
                    }}
                  </p>
                </ListDisclosure>
              </li>
            </ul>
          </div>
          <p>恢复后的未使用邀请码统一失效；已使用的邀请码担保历史保留。</p>
          <div v-if="detail.preview.missingAttachments.length">
            <p class="qsl-font-medium">以下原件缺失，不会随备份恢复：</p>
            <ul class="qsl-list-disc qsl-pl-5">
              <li
                v-for="missing in detail.preview.missingAttachments"
                :key="missing"
                class="qsl-break-all"
              >
                {{ missing }}
              </li>
            </ul>
            <label
              ><input v-model="confirmMissingFiles" type="checkbox" />
              我已核对缺失原件，仍要继续恢复</label
            >
          </div>
          <p v-else>未发现缺失原件。</p>
          <label class="qsl-block"
            ><input v-model="confirmRestore" type="checkbox" />
            我已核对预检结果，确认恢复到空目标</label
          >
          <VButton
            type="primary"
            :disabled="
              busy ||
              !confirmRestore ||
              (!!detail.preview.missingAttachments.length && !confirmMissingFiles)
            "
            @click="restore"
            >确认恢复</VButton
          >
          <VButton :disabled="busy" @click="showDetail(detail.job.id)">重新读取预检</VButton>
        </div>
      </VCard>
      <VCard title="任务记录" :body-class="['!qsl-p-0']">
        <ListFilterBar>
          <template #actions>
            <VButton :disabled="busy || loading" @click="load()">刷新</VButton>
          </template>
        </ListFilterBar>
        <p v-if="loading && !list" class="qsl-p-4" role="status">正在读取…</p>
        <VEmpty
          v-else-if="list && !list.jobs.length"
          title="暂无任务"
          message="创建备份或上传备份文件后在此查看。"
        />
        <div v-else-if="list" class="qsl-divide-y qsl-divide-gray-100">
          <div v-for="job in list.jobs" :key="job.id" class="qsl-list-item qsl-space-y-2">
            <p class="qsl-break-all qsl-font-medium">
              {{ job.kind === 'BACKUP' ? '备份' : '恢复' }} · {{ states[job.state] }} · {{ job.id }}
            </p>
            <p class="qsl-text-gray-600">
              执行人：{{ job.actor }} · 创建：{{ formatTime(job.createdAt)
              }}<span v-if="job.finishedAt"> · 结束：{{ formatTime(job.finishedAt) }}</span>
            </p>
            <p class="qsl-text-gray-600">
              进度：{{ job.completed }} / {{ job.total }} · 文件大小：{{ formatSize(job.size)
              }}<span v-if="job.policyName"> · 附件策略：{{ job.policyName }}</span>
            </p>
            <p v-if="job.sha256" class="qsl-break-all qsl-text-gray-600">
              SHA-256：{{ job.sha256 }}
            </p>
            <p v-if="job.reason" class="qsl-break-all qsl-text-red-600">{{ job.reason }}</p>
            <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
              <a
                v-if="job.kind === 'BACKUP' && job.state === 'READY'"
                :href="backupApi.downloadUrl(job.id)"
                class="qsl-text-primary"
                >下载备份 ZIP</a
              >
              <VButton
                v-if="job.kind === 'RESTORE' && job.state === 'READY'"
                size="sm"
                :disabled="busy"
                @click="showDetail(job.id)"
                >查看预检</VButton
              >
              <VButton
                v-if="job.kind === 'RESTORE' && job.state === 'PAUSED'"
                size="sm"
                :disabled="busy"
                @click="perform(() => backupApi.continue(job.id))"
                >继续恢复</VButton
              >
              <VButton
                v-if="
                  (job.kind === 'BACKUP' && job.state === 'READY') ||
                  (job.kind === 'RESTORE' && job.state === 'COMPLETED')
                "
                size="sm"
                :disabled="busy"
                type="danger"
                @click="clean(job)"
                >清理文件</VButton
              >
            </div>
          </div>
        </div>
      </VCard>
    </div>
  </section>
</template>
