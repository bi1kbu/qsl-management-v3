import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { effectScope, nextTick } from 'vue'
import { teamMailApi, type TeamMailMessage, type TeamMailTemplate } from './team-mail-api'
import { useTeamMail } from './use-team-mail'

vi.mock('./team-mail-api', () => ({
  teamMailApi: {
    capabilities: vi.fn(),
    templates: vi.fn(),
    template: vi.fn(),
    createTemplate: vi.fn(),
    updateTemplate: vi.fn(),
    retryTemplateAudit: vi.fn(),
    recipients: vi.fn(),
    preview: vi.fn(),
    send: vi.fn(),
    messages: vi.fn(),
    message: vi.fn(),
    request: vi.fn(),
    retryMessageAudit: vi.fn(),
  },
}))
const api = vi.mocked(teamMailApi)
const scopes: ReturnType<typeof effectScope>[] = []
let storage: Map<string, string>
const preview = {
  recipient: 'recipient@example.test',
  subject: '给 ZZ9ABC 的邮件',
  body: '这是已经核对的正文。',
  senderAddress: 'sender@example.test',
  senderName: '测试站点',
  previewDigest: 'fixed-preview',
}
const message = (state: TeamMailMessage['state'] = 'SUBMITTED_TO_SMTP'): TeamMailMessage => ({
  ...preview,
  id: 'mail-a',
  requestId: '00000000-0000-4000-8000-000000000001',
  state,
  failure: null,
  createdBy: 'admin',
  createdAt: '2026-12-07T00:00:00Z',
  startedAt: '2026-12-07T00:00:00Z',
  finishedAt: '2026-12-07T00:00:01Z',
  auditPending: false,
})
const template = (): TeamMailTemplate => ({
  id: 'template-a',
  version: 4,
  businessRevision: 'revision-a',
  name: '询址',
  subject: '给 {{呼号}} 的邮件',
  body: '{{说明}}',
  enabled: true,
  variables: ['呼号', '说明'],
  createdBy: 'admin',
  createdAt: '2026-12-07T00:00:00Z',
  updatedBy: 'admin',
  updatedAt: '2026-12-07T00:00:00Z',
  auditPending: false,
})
function httpError(status: number) {
  return { isAxiosError: true, response: { status, data: { message: `HTTP ${status}` } } }
}
async function flush() {
  await nextTick()
  await nextTick()
}
async function setup() {
  const scope = effectScope()
  scopes.push(scope)
  const state = scope.run(useTeamMail)!
  await state.load()
  return state
}
beforeEach(() => {
  vi.resetAllMocks()
  storage = new Map()
  vi.stubGlobal('sessionStorage', {
    getItem: (key: string) => storage.get(key) ?? null,
    setItem: (key: string, value: string) => storage.set(key, value),
    removeItem: (key: string) => storage.delete(key),
  })
  api.capabilities.mockResolvedValue({
    actorKey: 'actor-a',
    canManageTemplates: true,
    canViewAllRecords: false,
  })
  api.preview.mockResolvedValue(preview)
  api.templates.mockResolvedValue({ items: [], page: 1, size: 20, total: 0 })
})
afterEach(() => {
  scopes.splice(0).forEach((scope) => scope.stop())
  vi.unstubAllGlobals()
})

it('修改邮件或填空后丢弃旧预览，迟到的预览结果也不能重新开放发送', async () => {
  const state = await setup()
  state.draft.value = {
    recipient: 'recipient@example.test',
    subject: '给 {{呼号}}',
    body: '原文',
    variables: { 呼号: 'ZZ9ABC' },
  }
  let resolve!: (value: typeof preview) => void
  api.preview.mockReturnValueOnce(
    new Promise((done) => {
      resolve = done
    }),
  )
  const loading = state.renderPreview()
  state.draft.value.body = '修改后的正文'
  resolve(preview)
  await loading
  expect(state.preview.data.value).toBeUndefined()
  expect(state.canSend.value).toBe(false)
  await state.renderPreview()
  expect(state.canSend.value).toBe(true)
  state.draft.value.variables.呼号 = 'ZZ9XYZ'
  expect(state.canSend.value).toBe(false)
})

it('发送使用最终预览和摘要，浏览器只保存请求标识且同一请求不能再次提交', async () => {
  const state = await setup()
  state.draft.value = {
    recipient: 'recipient@example.test',
    subject: '原模板',
    body: '原正文',
    variables: {},
  }
  await state.renderPreview()
  api.send.mockResolvedValue(message())
  await state.send()
  expect(api.send).toHaveBeenCalledWith(
    expect.objectContaining({
      recipient: preview.recipient,
      subject: preview.subject,
      body: preview.body,
      previewDigest: preview.previewDigest,
      senderAddress: preview.senderAddress,
      senderName: preview.senderName,
    }),
  )
  expect(storage.size).toBe(1)
  expect([...storage.entries()]).toEqual([
    ['qsl-team-mail-request:actor-a', state.pendingRequestId.value],
  ])
  expect(JSON.stringify([...storage.values()])).not.toContain('@')
  await state.send()
  expect(api.send).toHaveBeenCalledTimes(1)
  expect(state.composeLocked.value).toBe(true)
})

it('提交响应未知后只查询原请求；查不到记录以及刷新页面均不能换请求重发', async () => {
  const state = await setup()
  await state.renderPreview()
  api.send.mockRejectedValue(httpError(503))
  await state.send()
  const requestId = state.pendingRequestId.value
  expect(requestId).not.toBe('')
  api.request.mockRejectedValue(httpError(404))
  await state.inspectRequest()
  await state.send()
  expect(state.pendingRequestId.value).toBe(requestId)
  expect(state.canSend.value).toBe(false)
  const restored = await setup()
  expect(restored.pendingRequestId.value).toBe(requestId)
  expect(restored.composeLocked.value).toBe(true)
  expect(api.request).toHaveBeenLastCalledWith(requestId)
  expect(api.send).toHaveBeenCalledTimes(1)
})

it('失败终态只能查询，新写邮件清空内容，不复制失败邮件或重发', async () => {
  const state = await setup()
  state.draft.value = {
    recipient: preview.recipient,
    subject: preview.subject,
    body: preview.body,
    variables: {},
  }
  await state.renderPreview()
  api.send.mockResolvedValue(message('FAILED'))
  await state.send()
  expect(state.canStartNew.value).toBe(true)
  state.startNew()
  expect(state.draft.value).toEqual({ recipient: '', subject: '', body: '', variables: {} })
  expect(state.preview.data.value).toBeUndefined()
  expect(state.request.data.value).toBeUndefined()
  expect(storage.size).toBe(0)
  expect(api.send).toHaveBeenCalledTimes(1)
})

it('页面任一请求发现撤权即清除邮件、模板和地址等已加载内容', async () => {
  const state = await setup()
  state.draft.value = {
    recipient: preview.recipient,
    subject: preview.subject,
    body: preview.body,
    variables: {},
  }
  state.detail.data.value = message()
  state.request.data.value = message()
  state.templates.data.value = { items: [template()], page: 1, size: 20, total: 1 }
  state.recipients.data.value = [
    { profileId: 'profile-a', callsign: 'ZZ9ABC', email: preview.recipient },
  ]
  api.messages.mockRejectedValue(httpError(403))
  await state.loadMessages()
  await flush()
  expect(state.denied.value).toBe(true)
  expect(state.allowed.value).toBe(false)
  expect(state.detail.data.value).toBeUndefined()
  expect(state.request.data.value).toBeUndefined()
  expect(state.templates.data.value).toBeUndefined()
  expect(state.recipients.data.value).toBeUndefined()
  expect(state.draft.value.body).toBe('')
  expect(state.draft.value.recipient).toBe('')
})

it('发送记录加载失败显示错误，不沿用前页数据或伪装为空列表', async () => {
  const state = await setup()
  state.messages.data.value = { items: [message()], page: 1, size: 20, total: 25 }
  state.messagePage.value = 2
  api.messages.mockRejectedValue(httpError(500))
  await state.loadMessages()
  expect(state.messages.data.value).toBeUndefined()
  expect(state.messages.failure.value?.status).toBe(500)
})

it('模板读取最新内容后填空，停用模板不能使用，编辑失败不会转成新建', async () => {
  const state = await setup()
  api.template.mockResolvedValue(template())
  await state.useTemplate('template-a')
  expect(state.variableNames.value).toEqual(['呼号', '说明'])
  state.draft.value.variables.呼号 = 'ZZ9ABC'
  state.draft.value.variables.说明 = '请提供通信地址'
  await state.renderPreview()
  expect(api.preview).toHaveBeenLastCalledWith({
    recipient: '',
    subject: template().subject,
    body: template().body,
    variables: { 呼号: 'ZZ9ABC', 说明: '请提供通信地址' },
  })
  state.freeWriting()
  api.template.mockResolvedValue({ ...template(), enabled: false })
  await state.useTemplate('template-a')
  expect(state.selectedTemplate.value).toBeUndefined()
  expect(state.failure.value?.message).toContain('停用')
  api.template.mockRejectedValue(httpError(500))
  await state.editTemplate('template-a')
  state.templateForm.value.name = '误覆盖'
  await state.saveTemplate()
  expect(api.createTemplate).not.toHaveBeenCalled()
  expect(state.templateNeedsReload.value).toBe(true)
})

it('不同账号身份不读取上一账号保留的请求', async () => {
  storage.set('qsl-team-mail-request:actor-old', '00000000-0000-4000-8000-000000000001')
  const state = await setup()
  expect(state.pendingRequestId.value).toBe('')
  expect(api.request).not.toHaveBeenCalled()
})
