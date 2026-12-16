import { computed, ref, shallowRef, watch } from 'vue'
import type { Page } from './card-api'
import { requestFailure, type RequestFailure } from './request-failure'
import {
  teamMailApi,
  type TeamMailCapabilities,
  type TeamMailMessage,
  type TeamMailPreview,
  type TeamMailRecipient,
  type TeamMailSummary,
  type TeamMailTemplate,
  type TeamMailTemplateInput,
} from './team-mail-api'
import { useScopedRequest } from './use-scoped-request'

const emptyDraft = () => ({
  recipient: '',
  subject: '',
  body: '',
  variables: {} as Record<string, string>,
})
const emptyTemplate = () => ({ name: '', subject: '', body: '', enabled: true })
const storageKey = (actorKey: string) => `qsl-team-mail-request:${actorKey}`

export function useTeamMail() {
  const capabilities = useScopedRequest<TeamMailCapabilities>()
  const templates = useScopedRequest<Page<TeamMailTemplate>>()
  const recipients = useScopedRequest<TeamMailRecipient[]>()
  const preview = useScopedRequest<TeamMailPreview>()
  const messages = useScopedRequest<Page<TeamMailSummary>>()
  const detail = useScopedRequest<TeamMailMessage>()
  const request = useScopedRequest<TeamMailMessage>()
  const editor = useScopedRequest<TeamMailTemplate>()
  const templateSelection = useScopedRequest<TeamMailTemplate>()
  const tab = ref('compose')
  const draft = ref(emptyDraft())
  const selectedTemplate = shallowRef<TeamMailTemplate>()
  const templateForm = ref(emptyTemplate())
  const templateBaseline = ref(JSON.stringify(templateForm.value))
  const templateVisible = ref(false)
  const templateId = ref('')
  const templateNeedsReload = ref(false)
  const pendingTemplate = shallowRef<TeamMailTemplateInput>()
  const templatePage = ref(1)
  const templateFilter = ref('all')
  const messagePage = ref(1)
  const recipientQuery = ref('')
  const pendingRequestId = ref('')
  const recoveryBlocked = ref(false)
  const denied = ref(false)
  const sending = ref(false)
  const savingTemplate = ref(false)
  const failure = shallowRef<RequestFailure>()
  const success = ref('')
  const allowed = computed(() => !!capabilities.data.value && !denied.value)
  const busy = computed(() => sending.value || savingTemplate.value)
  const composeLocked = computed(
    () => !allowed.value || busy.value || !!pendingRequestId.value || recoveryBlocked.value,
  )
  const templateDirty = computed(
    () => templateVisible.value && templateBaseline.value !== JSON.stringify(templateForm.value),
  )
  const dirty = computed(
    () =>
      templateDirty.value ||
      (!pendingRequestId.value &&
        !!(draft.value.recipient || draft.value.subject || draft.value.body)),
  )
  const canSend = computed(
    () => !composeLocked.value && !!preview.data.value && !preview.loading.value,
  )
  const canStartNew = computed(
    () => !busy.value && !!request.data.value && request.data.value.state !== 'STARTED',
  )
  const variableNames = computed(
    () =>
      selectedTemplate.value?.variables ?? [
        ...new Set(
          [
            ...`${draft.value.subject}\n${draft.value.body}`.matchAll(
              /\{\{\s*([\p{L}\p{N}_]{1,64})\s*\}\}/gu,
            ),
          ].map((match) => match[1]!),
        ),
      ],
  )

  function revoke(value: RequestFailure) {
    denied.value = true
    for (const state of [
      capabilities,
      templates,
      recipients,
      preview,
      messages,
      detail,
      request,
      editor,
      templateSelection,
    ])
      state.clear()
    draft.value = emptyDraft()
    selectedTemplate.value = undefined
    templateForm.value = emptyTemplate()
    templateVisible.value = false
    templateId.value = ''
    pendingTemplate.value = undefined
    failure.value = value
    success.value = ''
  }
  function acceptFailure(cause: unknown) {
    const value = requestFailure(cause)
    if (value.forbidden) revoke(value)
    else failure.value = value
    return value
  }
  for (const state of [
    capabilities,
    templates,
    recipients,
    preview,
    messages,
    detail,
    request,
    editor,
    templateSelection,
  ]) {
    watch(state.failure, (value) => {
      if (value?.forbidden) revoke(value)
    })
  }
  watch(
    draft,
    () => {
      preview.clear()
      success.value = ''
    },
    { deep: true, flush: 'sync' },
  )

  async function load() {
    const value = await capabilities.run(teamMailApi.capabilities)
    if (!value) return
    denied.value = false
    failure.value = undefined
    try {
      const saved = sessionStorage.getItem(storageKey(value.actorKey))
      if (saved && !/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(saved)) {
        throw new Error('本标签页保留的邮件请求无法读取，请先核对发送记录。')
      }
      pendingRequestId.value = saved ?? ''
      recoveryBlocked.value = false
      if (saved) await inspectRequest()
    } catch (cause) {
      recoveryBlocked.value = true
      acceptFailure(cause)
    }
  }
  async function loadTemplates() {
    if (!allowed.value) return
    return templates.run(() =>
      teamMailApi.templates(
        templatePage.value,
        templateFilter.value === 'all' ? undefined : templateFilter.value === 'enabled',
      ),
    )
  }
  async function loadMessages() {
    if (!allowed.value) return
    return messages.run(() => teamMailApi.messages(messagePage.value))
  }
  watch([templatePage, templateFilter], () => {
    if (tab.value === 'templates') void loadTemplates()
  })
  watch(messagePage, () => {
    if (tab.value === 'records') void loadMessages()
  })
  function changeTab(value: string | number) {
    if (!['compose', 'templates', 'records'].includes(String(value)) || busy.value) return
    tab.value = String(value)
    if (tab.value === 'templates') void loadTemplates()
    if (tab.value === 'records') void loadMessages()
  }
  async function searchRecipients() {
    if (composeLocked.value || !recipientQuery.value.trim()) return
    await recipients.run(() => teamMailApi.recipients(recipientQuery.value.trim()))
  }
  function chooseRecipient(value: TeamMailRecipient) {
    if (composeLocked.value) return
    draft.value.recipient = value.email
    recipients.clear()
    recipientQuery.value = ''
  }
  async function useTemplate(id: string) {
    if (composeLocked.value) return
    const value = await templateSelection.run(() => teamMailApi.template(id))
    if (!value || !allowed.value) return
    if (!value.enabled || value.auditPending) {
      failure.value = {
        forbidden: false,
        message: value.enabled
          ? '此模板审计待补记，请完成后再使用。'
          : '此模板已停用，请选择其他模板。',
      }
      return
    }
    selectedTemplate.value = value
    draft.value = {
      ...draft.value,
      subject: value.subject,
      body: value.body,
      variables: Object.fromEntries(value.variables.map((name) => [name, ''])),
    }
    tab.value = 'compose'
  }
  function freeWriting() {
    if (composeLocked.value) return
    selectedTemplate.value = undefined
    draft.value = { ...draft.value, subject: '', body: '', variables: {} }
  }
  async function renderPreview() {
    if (composeLocked.value || preview.loading.value) return
    failure.value = undefined
    const input = {
      ...draft.value,
      variables: Object.fromEntries(
        variableNames.value.map((name) => [name, draft.value.variables[name] ?? '']),
      ),
    }
    await preview.run(() => teamMailApi.preview(input))
  }
  async function send() {
    const value = preview.data.value
    const actorKey = capabilities.data.value?.actorKey
    if (!canSend.value || !value || !actorKey) return
    const requestId = crypto.randomUUID()
    const input = {
      requestId,
      recipient: value.recipient,
      subject: value.subject,
      body: value.body,
      previewDigest: value.previewDigest,
      senderAddress: value.senderAddress,
      senderName: value.senderName,
    }
    sending.value = true
    failure.value = undefined
    let persisted = false
    try {
      // Store only the opaque identity before sending so a refresh cannot silently start a replacement request.
      sessionStorage.setItem(storageKey(actorKey), requestId)
      persisted = true
      pendingRequestId.value = requestId
      request.clear()
      const result = await teamMailApi.send(input)
      if (allowed.value) request.data.value = result
    } catch (cause) {
      const value = acceptFailure(cause)
      if (!persisted) recoveryBlocked.value = true
      else if (
        value.status !== undefined &&
        value.status >= 400 &&
        value.status < 500 &&
        !value.forbidden
      ) {
        try {
          sessionStorage.removeItem(storageKey(actorKey))
          pendingRequestId.value = ''
          preview.clear()
        } catch (storageCause) {
          recoveryBlocked.value = true
          acceptFailure(storageCause)
        }
      }
    } finally {
      sending.value = false
    }
  }
  async function inspectRequest() {
    if (!allowed.value || !pendingRequestId.value || request.loading.value || sending.value) return
    await request.run(() => teamMailApi.request(pendingRequestId.value))
  }
  function startNew() {
    const actorKey = capabilities.data.value?.actorKey
    if (!canStartNew.value || !actorKey) return
    try {
      sessionStorage.removeItem(storageKey(actorKey))
    } catch (cause) {
      acceptFailure(cause)
      return
    }
    pendingRequestId.value = ''
    request.clear()
    draft.value = emptyDraft()
    selectedTemplate.value = undefined
    recipients.clear()
    recipientQuery.value = ''
    failure.value = undefined
    success.value = ''
  }
  function acceptTemplate(value: TeamMailTemplate) {
    templateId.value = value.id
    editor.data.value = value
    templateForm.value = {
      name: value.name,
      subject: value.subject,
      body: value.body,
      enabled: value.enabled,
    }
    templateBaseline.value = JSON.stringify(templateForm.value)
    templateNeedsReload.value = false
    pendingTemplate.value = undefined
  }
  function newTemplate() {
    if (busy.value || !allowed.value) return
    editor.clear()
    templateId.value = ''
    templateForm.value = emptyTemplate()
    templateBaseline.value = JSON.stringify(templateForm.value)
    templateVisible.value = true
    templateNeedsReload.value = false
    pendingTemplate.value = undefined
  }
  async function editTemplate(id: string) {
    if (busy.value || !allowed.value) return
    templateVisible.value = true
    templateId.value = id
    templateNeedsReload.value = true
    const value = await editor.run(() => teamMailApi.template(id))
    if (value) acceptTemplate(value)
  }
  async function saveTemplate() {
    if (
      busy.value ||
      !capabilities.data.value?.canManageTemplates ||
      editor.data.value?.auditPending ||
      templateNeedsReload.value
    )
      return
    savingTemplate.value = true
    failure.value = undefined
    success.value = ''
    const current = editor.data.value
    try {
      const input: TeamMailTemplateInput = pendingTemplate.value ?? {
        ...templateForm.value,
        requestId: current ? null : crypto.randomUUID(),
        version: current?.version ?? null,
        businessRevision: current?.businessRevision ?? null,
      }
      if (!current) pendingTemplate.value = input
      const value = current
        ? await teamMailApi.updateTemplate(current.id, input)
        : await teamMailApi.createTemplate(input)
      if (allowed.value) {
        acceptTemplate(value)
        success.value = '邮件模板已保存。'
        await loadTemplates()
      }
    } catch (cause) {
      const value = acceptFailure(cause)
      if (current) templateNeedsReload.value = true
      else if (value.status !== undefined && value.status >= 400 && value.status < 500)
        pendingTemplate.value = undefined
    } finally {
      savingTemplate.value = false
    }
  }
  async function retryTemplateAudit() {
    const value = editor.data.value
    if (!value || busy.value || !allowed.value) return
    savingTemplate.value = true
    try {
      const saved = await teamMailApi.retryTemplateAudit(value.id)
      if (allowed.value) {
        acceptTemplate(saved)
        await loadTemplates()
      }
    } catch (cause) {
      acceptFailure(cause)
    } finally {
      savingTemplate.value = false
    }
  }
  async function showMessage(id: string) {
    if (allowed.value) await detail.run(() => teamMailApi.message(id))
  }
  async function retryMessageAudit(value: TeamMailMessage) {
    if (busy.value || !allowed.value) return
    sending.value = true
    try {
      const saved = await teamMailApi.retryMessageAudit(value.id)
      if (!allowed.value) return
      if (request.data.value?.id === saved.id) request.data.value = saved
      if (detail.data.value?.id === saved.id) detail.data.value = saved
      if (tab.value === 'records') await loadMessages()
    } catch (cause) {
      acceptFailure(cause)
    } finally {
      sending.value = false
    }
  }

  return {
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
  }
}
