import { readFileSync } from 'node:fs'
import { runInNewContext } from 'node:vm'
import { expect, it, vi } from 'vitest'

const resource = (name: string) =>
  readFileSync(new URL(`../../src/main/resources/${name}`, import.meta.url), 'utf8')
const script = resource('static/invitation-registration.js')
const token = 'A'.repeat(43)
const requestId = '1b8d24f2-6c30-49f5-a654-38400decb020'
const base = '/apis/api.qsl.halo.run/v1alpha1/registration-invitation'
type Event = { preventDefault: () => void }
class Element {
  textContent = ''
  value = ''
  hidden = false
  disabled = false
  checked = false
  required = false
  dataset: Record<string, string> = {}
  children: Element[] = []
  listeners = new Map<string, ((event: Event) => unknown)[]>()
  addEventListener(name: string, listener: (event: Event) => unknown) {
    this.listeners.set(name, [...(this.listeners.get(name) || []), listener])
  }
  replaceChildren(...values: Element[]) {
    this.children = values
  }
  reportValidity() {
    return true
  }
  setCustomValidity(_value: string) {}
  set innerHTML(_value: string) {
    throw new Error('Untrusted HTML must never be inserted')
  }
}
const response = (value: unknown, status = 200) => ({
  ok: status >= 200 && status < 300,
  status,
  json: async () => value,
  text: async () => JSON.stringify(value),
})
const context = () => ({
  createdAt: '2026-11-24T00:00:00Z',
  expiresAt: '2026-12-01T00:00:00Z',
  registration: {
    allowRegistration: true,
    mustVerifyEmailOnRegistration: true,
    limits: { usernameMin: 4, usernameMax: 63, passwordMin: 5, passwordMax: 257 },
    agreements: [{ title: '<img src=x onerror=attack()>站点协议', url: 'javascript:attack()' }],
  },
  nativeCsrf: { headerName: 'X-NATIVE-CSRF', token: 'native-token' },
})
const settle = () => new Promise((resolve) => setImmediate(resolve))
function page(fetch: ReturnType<typeof vi.fn>, hash = `#${token}`) {
  const nodes = new Map<string, Element>()
  for (const match of resource('invitation-registration.html').matchAll(
    /<([a-z]+)[^>]*\bid="([^"]+)"[^>]*>/g,
  )) {
    const value = new Element()
    value.hidden = /\bhidden\b/.test(match[0])
    value.disabled = /\bdisabled\b/.test(match[0])
    nodes.set(match[2], value)
  }
  const element = (id: string) => {
    const result = nodes.get(id)
    if (!result) throw new Error('Missing actual page node ' + id)
    return result
  }
  const history = { replaceState: vi.fn() }
  const timeout = vi.fn()
  runInNewContext(script, {
    document: { getElementById: element, createElement: () => new Element() },
    location: { hash, pathname: '/qsl/invite', origin: 'https://radio.example.invalid' },
    history,
    crypto: { randomUUID: () => requestId },
    fetch,
    URL,
    setTimeout: timeout,
    clearTimeout: vi.fn(),
    addEventListener: vi.fn(),
  })
  async function fire(id: string, name = 'click') {
    for (const listener of element(id).listeners.get(name) || []) {
      await listener({ preventDefault: vi.fn() })
    }
    await settle()
  }
  const fill = () => {
    for (const [id, value] of Object.entries({
      username: ' invitee ',
      displayName: ' Invited user ',
      email: 'invitee@example.invalid',
      password: 'private-password',
      confirmPassword: 'private-password',
      emailCode: '123456',
    }))
      element(id).value = value
    element('agreedToTerms').checked = true
  }
  return { element, fire, fill, history, timeout }
}
const fetchWith = (signup: () => Promise<unknown>, status?: () => Promise<unknown>) =>
  vi.fn(async (url: string, _input?: unknown) => {
    if (url === base + '/session') return response({ token: 'self-token' })
    if (url === base + '/context') return response(context())
    if (url === base + '/signup') return signup()
    if (url === base + '/status' && status) return status()
    if (url === '/signup/send-email-code') return response({})
    throw new Error('Unexpected request: ' + url)
  })

it('邀请码仅从fragment读取，错误链接不发送请求', async () => {
  const fetch = vi.fn()
  const view = page(fetch, '#bad')
  await settle()
  expect(fetch).not.toHaveBeenCalled()
  expect(view.element('status').textContent).toContain('链接格式无效')
})

it('受邀人用返回的起止时间显示本地日期和实际时长', async () => {
  const issued = { ...context(), createdAt: '2026-11-25T00:00:00Z' }
  const fetch = vi.fn(async (url: string) =>
    response(url === base + '/session' ? { token: 'self-token' } : issued),
  )
  const view = page(fetch)
  await settle()
  const expiry = view.element('expiry')
  expect(expiry.hidden).toBe(false)
  expect(expiry.textContent).toContain(new Date(issued.createdAt).toLocaleString())
  expect(expiry.textContent).toContain(new Date(issued.expiresAt).toLocaleString())
  expect(expiry.textContent).toContain('6 天')
})

it('验证码沿用原生端点及CSRF，协议原文作为文本呈现', async () => {
  const fetch = fetchWith(async () => response({}))
  const view = page(fetch)
  await settle()
  view.fill()
  await view.fire('send-code')
  const call = fetch.mock.calls.find(([url]) => url === '/signup/send-email-code')
  expect(call?.[1]).toMatchObject({
    method: 'POST',
    credentials: 'same-origin',
    headers: { 'Content-Type': 'application/json', 'X-NATIVE-CSRF': 'native-token' },
    body: JSON.stringify({ email: 'invitee@example.invalid' }),
  })
  expect(view.element('agreements').children[0].textContent).toContain('<img src=x')
  expect(view.element('agreements').children[0]).not.toHaveProperty('href')
  expect(view.element('code-status').textContent).toBe('验证码请求已提交，请检查邮箱。')
  expect(view.timeout).toHaveBeenCalledWith(expect.any(Function), 60000)
})

it('提交结果未知冻结字段，固定原命令只查询状态且清空密码验证码', async () => {
  const fetch = fetchWith(
    async () => {
      throw new Error('Network disconnected')
    },
    async () =>
      response({
        requestId,
        state: 'UNKNOWN',
        userCreated: true,
        currentAccountMatches: true,
        reason: '已找到本次创建账号，后续处理待核对',
      }),
  )
  const view = page(fetch)
  await settle()
  view.fill()
  await view.fire('registration-form', 'submit')
  expect(view.element('registration-fields').disabled).toBe(true)
  expect(view.element('password').value).toBe('')
  expect(view.element('confirmPassword').value).toBe('')
  expect(view.element('emailCode').value).toBe('')
  expect(view.history.replaceState).toHaveBeenLastCalledWith(
    null,
    '',
    `/qsl/invite#${token}.${requestId}`,
  )
  await view.fire('registration-form', 'submit')
  await view.fire('check-result')
  expect(fetch.mock.calls.filter(([url]) => url === base + '/signup')).toHaveLength(1)
  expect(fetch.mock.calls.find(([url]) => url === base + '/status')?.[1]).toMatchObject({
    body: JSON.stringify({ requestId, token }),
  })
  expect(view.element('status').textContent).toContain('后续处理待核对')
  expect(view.element('registration-fields').disabled).toBe(true)
})

it('刷新带原命令的链接只核对，不加载新注册表单或重调signup', async () => {
  const fetch = fetchWith(
    async () => response({}),
    async () =>
      response({ requestId, state: 'COMPLETED', userCreated: true, currentAccountMatches: false }),
  )
  const view = page(fetch, `#${token}.${requestId}`)
  await settle()
  expect(fetch.mock.calls.map(([url]) => url)).toEqual([base + '/session', base + '/status'])
  expect(view.element('status').textContent).toContain('历史记录已完成')
  expect(view.element('status').textContent).toContain('当前账号身份未能匹配')
  expect(view.element('registration-form').hidden).toBe(true)
})

it.each([400, 503])('明确入站拒绝和未知写入%s分别处理，不把503当未创建', async (status) => {
  const fetch = fetchWith(async () => response({ message: '无法完成请求' }, status))
  const view = page(fetch)
  await settle()
  view.fill()
  await view.fire('registration-form', 'submit')
  expect(view.element('registration-fields').disabled).toBe(status === 503)
  expect(view.element('check-result').hidden).toBe(status !== 503)
  expect(view.element('request-label').hidden).toBe(status === 400)
})
