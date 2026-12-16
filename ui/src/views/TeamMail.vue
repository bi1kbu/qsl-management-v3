<script setup lang="ts">
import {
  Dialog,
  IconTeam,
  VAlert,
  VButton,
  VCard,
  VEmpty,
  VPageHeader,
  VTabbar,
} from '@halo-dev/components'
import { computed, onMounted } from 'vue'
import HeaderSearchField from '../components/HeaderSearchField.vue'
import ListCardHeader from '../components/ListCardHeader.vue'
import ListPagination from '../components/ListPagination.vue'
import PageHeaderContext from '../components/PageHeaderContext.vue'
import RequestState from '../components/RequestState.vue'
import TeamMailMessageDetail from '../components/TeamMailMessageDetail.vue'
import { teamMailStateLabels } from '../team-mail-api'
import { useTeamMail } from '../use-team-mail'
import { useUnsavedForm } from '../use-unsaved-form'
import { displayInstant, displayTimeText } from '../time-display'
import { useTimeDisplay } from '../use-time-display'

const {
  capabilities,
  templates,
  recipients,
  preview,
  messages,
  detail,
  request,
  editor,
  templateSelection,
  tab,
  draft,
  selectedTemplate,
  templateForm,
  templateVisible,
  templateId,
  templateNeedsReload,
  pendingTemplate,
  templatePage,
  templateFilter,
  messagePage,
  recipientQuery,
  pendingRequestId,
  recoveryBlocked,
  denied,
  sending,
  savingTemplate,
  failure,
  success,
  allowed,
  busy,
  composeLocked,
  templateDirty,
  dirty,
  canSend,
  canStartNew,
  variableNames,
  load,
  loadTemplates,
  loadMessages,
  changeTab,
  searchRecipients,
  chooseRecipient,
  useTemplate,
  freeWriting,
  renderPreview,
  send,
  inspectRequest,
  startNew,
  newTemplate,
  editTemplate,
  saveTemplate,
  retryTemplateAudit,
  showMessage,
  retryMessageAudit,
} = useTeamMail()
const { timeZone } = useTimeDisplay()
const templateLocked = computed(
  () =>
    busy.value ||
    !!pendingTemplate.value ||
    !!editor.data.value?.auditPending ||
    templateNeedsReload.value ||
    editor.loading.value,
)
useUnsavedForm(dirty, busy)
onMounted(load)

function discardTemplateThen(action: () => void) {
  if (busy.value || pendingTemplate.value) return
  if (!templateDirty.value) return action()
  Dialog.warning({
    title: '放弃模板的未保存修改？',
    description: '已保存的共享模板保持不变。',
    confirmText: '放弃修改',
    cancelText: '继续编辑',
    showCancel: true,
    onConfirm: action,
  })
}
function replaceDraftThen(action: () => void) {
  if (composeLocked.value) return
  if (!draft.value.subject && !draft.value.body) return action()
  Dialog.warning({
    title: '替换当前邮件文字？',
    description: '收件人保留，当前标题、正文和填空内容将被替换。',
    confirmText: '替换文字',
    cancelText: '继续编辑',
    showCancel: true,
    onConfirm: action,
  })
}
function confirmSend() {
  const value = preview.data.value
  if (!canSend.value || !value) return
  Dialog.warning({
    title: '发送这封邮件？',
    description: `将以 Halo 邮件设置中的发件身份，向 ${value.recipient} 发送下方预览内容。每封仅提交一次，失败或结果未知均不重试。`,
    confirmText: '确认发送',
    cancelText: '继续核对',
    showCancel: true,
    onConfirm: () => {
      if (preview.data.value === value) return send()
    },
  })
}
</script>

<template>
  <section class="qsl-min-w-0">
    <VPageHeader title="邮件发送">
      <template #icon><IconTeam /></template>
      <template #actions><PageHeaderContext scope="团队（站点）" /></template>
    </VPageHeader>
    <div class="qsl-space-y-4 qsl-p-4">
      <RequestState
        :loading="capabilities.loading.value"
        :failure="capabilities.failure.value"
        @retry="load"
      />
      <VAlert
        v-if="denied"
        type="error"
        :closable="false"
        title="没有邮件发送权限"
        description="此功能仅供呼号管理员和超级管理员使用。"
      />
      <VAlert
        v-if="failure && !denied"
        type="error"
        :closable="false"
        title="未能完成操作"
        :description="failure.message"
      />
      <VAlert v-if="success && allowed" type="success" :closable="false" :title="success" />
      <template v-if="allowed">
        <VTabbar
          :active-id="tab"
          :items="[
            { id: 'compose', label: '写邮件' },
            { id: 'templates', label: '邮件模板' },
            { id: 'records', label: '发送记录' },
          ]"
          @change="changeTab"
        />
        <div v-show="tab === 'compose'" class="qsl-space-y-4">
          <VAlert
            v-if="recoveryBlocked"
            type="warning"
            :closable="false"
            title="暂不能开始新的邮件提交"
            description="请核对本标签页保存的请求与发送记录后重新读取。"
          >
            <template #actions><VButton :disabled="busy" @click="load">重新读取</VButton></template>
          </VAlert>
          <VAlert
            v-if="pendingRequestId && !request.data.value"
            type="warning"
            :closable="false"
            title="发送结果待核对"
            description="已保留原发送请求。查询结果不会再次发送邮件；暂未查到记录也不代表没有发送。"
          >
            <template #actions
              ><VButton :disabled="busy || request.loading.value" @click="inspectRequest"
                >查询原发送结果</VButton
              ></template
            >
          </VAlert>
          <RequestState
            :loading="request.loading.value"
            :failure="request.failure.value"
            @retry="inspectRequest"
          />
          <template v-if="request.data.value">
            <TeamMailMessageDetail
              :message="request.data.value"
              :busy="busy"
              @retry-audit="retryMessageAudit"
            />
            <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
              <VButton :disabled="busy || request.loading.value" @click="inspectRequest"
                >查询最新结果</VButton
              >
              <VButton v-if="canStartNew" @click="startNew">写一封新邮件</VButton>
            </div>
          </template>
          <VCard v-if="!request.data.value" title="撰写邮件">
            <div class="qsl-space-y-4">
              <fieldset :disabled="composeLocked" class="qsl-space-y-4">
                <FormKit
                  v-model="draft.recipient"
                  type="email"
                  label="收件邮箱"
                  :maxlength="254"
                  :delay="0"
                  help="每封一个收件人，可手动填写或从呼号档案选取。"
                />
                <form
                  class="qsl-flex qsl-flex-wrap qsl-items-end qsl-gap-2"
                  @submit.prevent="searchRecipients"
                >
                  <HeaderSearchField
                    v-model="recipientQuery"
                    label="呼号档案搜索"
                    placeholder="输入呼号查询联系邮箱"
                    :disabled="composeLocked"
                  />
                  <VButton
                    :disabled="composeLocked || !recipientQuery.trim() || recipients.loading.value"
                    @click="searchRecipients"
                    >查询档案</VButton
                  >
                </form>
                <RequestState
                  :loading="recipients.loading.value"
                  :failure="recipients.failure.value"
                  @retry="searchRecipients"
                />
                <template v-if="recipients.data.value">
                  <p v-if="!recipients.data.value.length" class="qsl-text-sm qsl-text-gray-500">
                    没有找到可选的档案联系邮箱，可手动填写。
                  </p>
                  <ul v-else class="qsl-divide-y qsl-divide-gray-100">
                    <li
                      v-for="item in recipients.data.value"
                      :key="item.profileId"
                      class="qsl-flex qsl-flex-wrap qsl-items-center qsl-justify-between qsl-gap-2 qsl-py-2"
                    >
                      <span class="qsl-break-all qsl-text-sm"
                        >{{ item.callsign }} · {{ item.email }}</span
                      >
                      <VButton size="sm" :disabled="composeLocked" @click="chooseRecipient(item)"
                        >使用此邮箱</VButton
                      >
                    </li>
                  </ul>
                </template>
                <div class="qsl-flex qsl-flex-wrap qsl-items-center qsl-gap-2">
                  <span class="qsl-text-sm">{{
                    selectedTemplate ? `已选模板：${selectedTemplate.name}` : '自由撰写'
                  }}</span>
                  <VButton :disabled="composeLocked" @click="changeTab('templates')"
                    >选择邮件模板</VButton
                  >
                  <VButton
                    v-if="selectedTemplate"
                    :disabled="composeLocked"
                    @click="replaceDraftThen(freeWriting)"
                    >改为自由撰写</VButton
                  >
                </div>
                <RequestState
                  :loading="templateSelection.loading.value"
                  :failure="templateSelection.failure.value"
                />
                <FormKit
                  v-model="draft.subject"
                  type="text"
                  label="邮件标题"
                  :maxlength="200"
                  :delay="0"
                  :disabled="composeLocked || !!selectedTemplate"
                />
                <FormKit
                  v-model="draft.body"
                  type="textarea"
                  label="邮件正文"
                  :maxlength="20000"
                  :rows="10"
                  :delay="0"
                  :disabled="composeLocked || !!selectedTemplate"
                  help="以纯文本发送，不支持附件。"
                />
                <div v-if="variableNames.length" class="qsl-grid qsl-gap-3 sm:qsl-grid-cols-2">
                  <FormKit
                    v-for="name in variableNames"
                    :key="name"
                    v-model="draft.variables[name]"
                    type="text"
                    :label="name"
                    :delay="0"
                    :disabled="composeLocked"
                  />
                </div>
                <VButton
                  type="secondary"
                  :disabled="
                    composeLocked ||
                    !draft.recipient.trim() ||
                    !draft.subject.trim() ||
                    preview.loading.value
                  "
                  @click="renderPreview"
                  >预览邮件</VButton
                >
              </fieldset>
            </div>
          </VCard>
          <RequestState
            :loading="preview.loading.value"
            :failure="preview.failure.value"
            @retry="renderPreview"
          />
          <VCard v-if="preview.data.value && !pendingRequestId" title="发送前预览">
            <div class="qsl-space-y-3">
              <p class="qsl-break-all qsl-text-sm">
                发件人／默认回复地址：{{ preview.data.value.senderName }} &lt;{{
                  preview.data.value.senderAddress
                }}&gt;
              </p>
              <p class="qsl-break-all qsl-text-sm">收件人：{{ preview.data.value.recipient }}</p>
              <p class="qsl-break-words qsl-font-medium">{{ preview.data.value.subject }}</p>
              <p class="qsl-whitespace-pre-wrap qsl-break-words qsl-text-sm">
                {{ preview.data.value.body || '（正文为空）' }}
              </p>
              <VButton type="secondary" :disabled="!canSend" :loading="sending" @click="confirmSend"
                >确认并发送</VButton
              >
            </div>
          </VCard>
        </div>

        <div v-show="tab === 'templates'" class="qsl-space-y-4">
          <VCard :body-class="['!qsl-p-0']">
            <template #header
              ><ListCardHeader title="共享邮件模板">
                <div class="qsl-list-toolbar">
                  <FormKit
                    v-model="templateFilter"
                    type="select"
                    label="模板状态"
                    :options="[
                      { value: 'all', label: '全部' },
                      { value: 'enabled', label: '启用' },
                      { value: 'disabled', label: '停用' },
                    ]"
                    :delay="0"
                    outer-class="!qsl-m-0 !qsl-py-0"
                    @input="templatePage = 1"
                  />
                  <VButton :disabled="busy" @click="loadTemplates">刷新</VButton>
                  <VButton
                    type="secondary"
                    :disabled="busy || !!pendingTemplate"
                    @click="discardTemplateThen(newTemplate)"
                    >新建模板</VButton
                  >
                </div>
              </ListCardHeader></template
            >
            <p class="qsl-p-4 qsl-text-sm qsl-text-gray-500">
              模板全站共享，呼号管理员和超级管理员均可维护。保存后供之后撰写使用，已发送内容保持不变。
            </p>
            <RequestState
              :loading="templates.loading.value"
              :failure="templates.failure.value"
              @retry="loadTemplates"
            />
            <template v-if="templates.data.value">
              <VEmpty
                v-if="!templates.data.value.items.length"
                title="没有符合条件的模板"
                message="可调整模板状态或新建模板。"
              />
              <ul v-else class="qsl-divide-y qsl-divide-gray-100">
                <li v-for="item in templates.data.value.items" :key="item.id" class="qsl-list-row">
                  <div class="qsl-min-w-0 qsl-flex-1">
                    <strong class="qsl-break-words qsl-text-sm">{{ item.name }}</strong>
                    <p class="qsl-break-words qsl-text-sm qsl-text-gray-600">{{ item.subject }}</p>
                    <p class="qsl-text-xs qsl-text-gray-500">
                      {{ item.enabled ? '启用' : '停用' }} · {{ item.updatedBy }} ·
                      {{ displayTimeText(displayInstant(item.updatedAt, timeZone))
                      }}{{ item.auditPending ? ' · 审计待补记' : '' }}
                    </p>
                  </div>
                  <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
                    <VButton
                      size="sm"
                      :disabled="composeLocked || !item.enabled || item.auditPending"
                      @click="replaceDraftThen(() => useTemplate(item.id))"
                      >用于写邮件</VButton
                    >
                    <VButton
                      size="sm"
                      :disabled="busy || !!pendingTemplate"
                      @click="discardTemplateThen(() => editTemplate(item.id))"
                      >编辑模板</VButton
                    >
                  </div>
                </li>
              </ul>
            </template>
            <template v-if="templates.data.value" #footer
              ><ListPagination
                :page="templatePage"
                :size="templates.data.value.size"
                :total="templates.data.value.total"
                :disabled="busy"
                @change="(value) => (templatePage = value)"
            /></template>
          </VCard>
          <VCard
            v-if="templateVisible"
            :title="editor.data.value ? '编辑共享模板' : '新建共享模板'"
          >
            <div class="qsl-space-y-4">
              <RequestState :loading="editor.loading.value" :failure="editor.failure.value" />
              <VAlert
                v-if="pendingTemplate"
                type="warning"
                :closable="false"
                title="模板创建结果待核对"
                description="已保留原创建内容，请核对原请求，勿重复新建。"
              />
              <VAlert
                v-if="templateNeedsReload"
                type="warning"
                :closable="false"
                title="请重新读取模板后再编辑"
                description="当前版本可能已经变化。重新读取将替换尚未保存的修改。"
              >
                <template #actions
                  ><VButton
                    :disabled="busy"
                    @click="discardTemplateThen(() => templateId && editTemplate(templateId))"
                    >重新读取</VButton
                  ></template
                >
              </VAlert>
              <VAlert
                v-if="editor.data.value?.auditPending"
                type="warning"
                :closable="false"
                title="模板已保存，审计待补记"
                ><template #actions
                  ><VButton :disabled="busy" @click="retryTemplateAudit"
                    >补记审计</VButton
                  ></template
                ></VAlert
              >
              <fieldset :disabled="templateLocked" class="qsl-space-y-4">
                <FormKit
                  v-model="templateForm.name"
                  type="text"
                  label="模板名称"
                  :maxlength="100"
                  :delay="0"
                />
                <FormKit
                  v-model="templateForm.enabled"
                  type="checkbox"
                  label="启用模板"
                  :delay="0"
                />
                <FormKit
                  v-model="templateForm.subject"
                  type="text"
                  label="邮件标题模板"
                  :maxlength="200"
                  :delay="0"
                />
                <FormKit
                  v-model="templateForm.body"
                  type="textarea"
                  label="邮件正文模板"
                  :maxlength="20000"
                  :rows="10"
                  :delay="0"
                />
                <p
                  class="qsl-text-sm qsl-text-gray-500"
                  v-text="
                    '使用 {{对方呼号}}、{{补充说明}} 等占位符，写邮件时逐项填空。变量名可含中文、字母、数字和下划线。'
                  "
                />
              </fieldset>
              <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
                <VButton
                  type="secondary"
                  :loading="savingTemplate"
                  :disabled="
                    busy ||
                    templateNeedsReload ||
                    !!editor.data.value?.auditPending ||
                    (!pendingTemplate &&
                      (!templateDirty || !templateForm.name.trim() || !templateForm.subject.trim()))
                  "
                  @click="saveTemplate"
                  >{{ pendingTemplate ? '核对原创建请求' : '保存模板' }}</VButton
                >
                <VButton
                  :disabled="busy || !!pendingTemplate"
                  @click="discardTemplateThen(() => (templateVisible = false))"
                  >关闭编辑</VButton
                >
              </div>
            </div>
          </VCard>
        </div>

        <div v-show="tab === 'records'" class="qsl-space-y-4">
          <VCard :body-class="['!qsl-p-0']">
            <template #header
              ><ListCardHeader
                :title="
                  capabilities.data.value?.canViewAllRecords ? '全站发送记录' : '我的发送记录'
                "
                ><VButton :disabled="messages.loading.value" @click="loadMessages"
                  >刷新</VButton
                ></ListCardHeader
              ></template
            >
            <RequestState
              :loading="messages.loading.value"
              :failure="messages.failure.value"
              @retry="loadMessages"
            />
            <template v-if="messages.data.value">
              <VEmpty
                v-if="!messages.data.value.items.length"
                title="暂无发送记录"
                message="已提交的邮件会在此保留内容和实际结果。"
              />
              <div v-else class="qsl-overflow-x-auto">
                <table class="qsl-data-table">
                  <thead>
                    <tr>
                      <th>时间</th>
                      <th>收件人</th>
                      <th>标题</th>
                      <th>操作人</th>
                      <th>结果</th>
                      <th>操作</th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="item in messages.data.value.items" :key="item.id">
                      <td>{{ displayTimeText(displayInstant(item.createdAt, timeZone)) }}</td>
                      <td class="qsl-break-all">{{ item.recipient }}</td>
                      <td class="qsl-break-words">{{ item.subject }}</td>
                      <td>{{ item.createdBy }}</td>
                      <td>
                        {{ teamMailStateLabels[item.state]
                        }}{{ item.auditPending ? ' · 审计待补记' : '' }}
                      </td>
                      <td><VButton size="sm" @click="showMessage(item.id)">查看</VButton></td>
                    </tr>
                  </tbody>
                </table>
              </div>
            </template>
            <template v-if="messages.data.value" #footer
              ><ListPagination
                :page="messagePage"
                :size="messages.data.value.size"
                :total="messages.data.value.total"
                :disabled="messages.loading.value"
                @change="(value) => (messagePage = value)"
            /></template>
          </VCard>
          <RequestState :loading="detail.loading.value" :failure="detail.failure.value" />
          <TeamMailMessageDetail
            v-if="detail.data.value"
            :message="detail.data.value"
            :busy="busy"
            @retry-audit="retryMessageAudit"
          />
        </div>
      </template>
    </div>
  </section>
</template>
