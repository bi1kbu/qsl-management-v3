import { readFileSync } from 'node:fs'
import { runInNewContext } from 'node:vm'
import { expect, it, vi } from 'vitest'

const resource = (name: string) =>
  readFileSync(new URL(`../../src/main/resources/${name}`, import.meta.url), 'utf8')
const script = resource('static/invitation-registration.js')
const token = 'AX1H2N4P'
const requestId = '1b8d24f2-6c30-49f5-a654-38400decb020'
const base = '/apis/api.qsl.halo.run/v1alpha1/registration-invitation'
type Event = { preventDefault: () => void; isComposing?: boolean }
class Element {
  textContent = ''
  private inputValue = ''
  selectionStart = 0
  selectionEnd = 0
  selectionDirection = 'none'
  hidden = false
  disabled = false
  readOnly = false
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
  focus() {}
  setCustomValidity(_value: string) {}
  get value() {
    return this.inputValue
  }
  set value(value: string) {
    if (this.inputValue !== value) this.setSelectionRange(value.length, value.length, 'none')
    this.inputValue = value
  }
  setSelectionRange(start: number, end: number, direction: string) {
    this.selectionStart = start
    this.selectionEnd = end
    this.selectionDirection = direction
  }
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
function page(fetch: ReturnType<typeof vi.fn>, hash = `#${token}`, allowRegistration = true) {
  const nodes = new Map<string, Element>()
  const html = resource('invitation-registration.html').replace(
    '{{allowRegistration}}',
    String(allowRegistration),
  )
  for (const match of html.matchAll(/<([a-z]+)[^>]*\bid="([^"]+)"[^>]*>/g)) {
    const value = new Element()
    value.hidden = /\bhidden\b/.test(match[0])
    value.disabled = /\bdisabled\b/.test(match[0])
    const allowed = match[0].match(/\bdata-allow-registration="([^"]+)"/)?.[1]
    if (allowed) value.dataset.allowRegistration = allowed
    const href = match[0].match(/\bhref="([^"]+)"/)?.[1]
    if (href) Object.assign(value, { href })
    nodes.set(match[2], value)
  }
  const element = (id: string) => {
    const result = nodes.get(id)
    if (!result) throw new Error('Missing actual page node ' + id)
    return result
  }
  const history = { replaceState: vi.fn() }
  const timeout = vi.fn<(handler: () => void, delay: number) => void>()
  const replaceLocation = vi.fn()
  let now = Date.now()
  runInNewContext(script, {
    document: { getElementById: element, createElement: () => new Element() },
    location: {
      hash,
      pathname: '/qsl/invite',
      origin: 'https://radio.example.invalid',
      replace: replaceLocation,
    },
    history,
    Date: class extends Date {
      static now() {
        return now
      }
    },
    crypto: { randomUUID: () => requestId },
    fetch,
    URL,
    setTimeout: timeout,
    clearTimeout: vi.fn(),
    addEventListener: vi.fn(),
  })
  async function fire(id: string, name = 'click', event: Partial<Event> = {}) {
    for (const listener of element(id).listeners.get(name) || []) {
      await listener({ preventDefault: vi.fn(), ...event })
    }
    await settle()
  }
  const fill = () => {
    for (const [id, value] of Object.entries({
      username: ' invitee ',
      callsign: ' bg1abc ',
      email: 'invitee@example.invalid',
      password: 'private-password',
      confirmPassword: 'private-password',
      emailCode: '123456',
    }))
      element(id).value = value
    element('agreedToTerms').checked = true
  }
  const elapse = (milliseconds: number) => {
    now += milliseconds
    timeout.mock.lastCall?.[0]()
  }
  return { element, fire, fill, history, timeout, elapse, replaceLocation }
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

it('格式有误的旧链接不发请求，仍可手动填写邀请码', async () => {
  const fetch = vi.fn()
  const view = page(fetch, '#bad')
  await settle()
  expect(fetch).not.toHaveBeenCalled()
  expect(view.element('status').textContent).toContain('链接格式无效')
  expect(view.element('registration-form').hidden).toBe(false)
  expect(view.element('normal-registration').hidden).toBe(false)
  expect(view.element('invitation-code').readOnly).toBe(false)
  expect(view.element('registration-fields').hidden).toBe(true)
})

it.each(['', '#bad', `#${token}`])('站点关闭注册时打开邀请页 %s 直接显示提示', async (hash) => {
  const fetch = vi.fn()
  const view = page(fetch, hash, false)

  expect(view.element('status').textContent).toBe('暂不允许注册新用户')
  expect(view.element('registration-form').hidden).toBe(true)
  expect(view.element('normal-registration').hidden).toBe(true)
  expect(view.element('registration-links').hidden).toBe(false)
  expect(view.element('login')).toHaveProperty('href', '/login')
  await view.fire('verify-invitation')
  await view.fire('registration-form', 'submit')
  expect(fetch).not.toHaveBeenCalled()
})

it('核对邀请码时发现注册已关闭，会收起注册入口', async () => {
  const value = context()
  value.registration.allowRegistration = false
  const fetch = vi.fn(async (url: string) =>
    response(url === base + '/session' ? { token: 'self-token' } : value),
  )
  const view = page(fetch)
  await settle()

  expect(view.element('status').textContent).toBe('暂不允许注册新用户')
  expect(view.element('registration-form').hidden).toBe(true)
  expect(view.element('normal-registration').hidden).toBe(true)
})

it('链接带入邀请码，手动换码后须重新核对，呼号统一为显示名称', async () => {
  const alt = 'BA2Q3V5R'
  const fetch = fetchWith(async () => response({ requestId, state: 'UNKNOWN' }))
  const view = page(fetch)
  await settle()
  expect(view.element('invitation-code').value).toBe(token)
  expect(view.element('registration-fields').hidden).toBe(false)
  view.element('invitation-code').value = ` ${alt.toLowerCase()} `
  await view.fire('invitation-code', 'input')
  expect(view.element('registration-fields').hidden).toBe(true)
  await view.fire('verify-invitation')
  expect(view.element('invitation-code').value).toBe(alt)
  expect(fetch.mock.calls.filter(([url]) => url === base + '/context').at(-1)?.[1]).toMatchObject({
    body: JSON.stringify({ token: alt }),
  })
  view.fill()
  await view.fire('registration-form', 'submit')
  const submitted = fetch.mock.calls.find(([url]) => url === base + '/signup')?.[1] as {
    body: string
  }
  expect(JSON.parse(submitted.body)).toMatchObject({
    token: alt,
    callsign: 'BG1ABC',
    registration: { displayName: 'BG1ABC', username: 'invitee', emailCode: '123456' },
  })
  expect(view.element('invitation-code').readOnly).toBe(true)
})

it('输入或粘贴呼号时立即转大写，并保留光标位置和选择方向', async () => {
  const view = page(fetchWith(async () => response({})))
  const callsign = view.element('callsign')

  callsign.value = 'bg1abC'
  callsign.setSelectionRange(3, 4, 'backward')
  await view.fire('callsign', 'input')

  expect(callsign.value).toBe('BG1ABC')
  expect([callsign.selectionStart, callsign.selectionEnd, callsign.selectionDirection]).toEqual([
    3,
    4,
    'backward',
  ])
})

it('等待输入法选字结束，只转换呼号中的英文字母', async () => {
  const view = page(fetchWith(async () => response({})))
  const callsign = view.element('callsign')
  callsign.value = 'bg1aß'

  await view.fire('callsign', 'input', { isComposing: true })
  expect(callsign.value).toBe('bg1aß')

  await view.fire('callsign', 'compositionend')
  expect(callsign.value).toBe('BG1Aß')
})

it('旧的长邀请码链接保留原样，新的短码必须同时包含字母和数字', async () => {
  const legacy = 'Aa_-' + 'A'.repeat(39)
  const fetch = fetchWith(async () => response({}))
  const view = page(fetch, `#${legacy}`)
  await settle()
  expect(view.element('invitation-code').value).toBe(legacy)
  expect(fetch.mock.calls.find(([url]) => url === base + '/context')?.[1]).toMatchObject({
    body: JSON.stringify({ token: legacy }),
  })
  fetch.mockClear()
  for (const badCode of ['ABCDEFGH', '12345678', 'BO123BCD', 'BI123BCD']) {
    view.element('invitation-code').value = badCode
    await view.fire('invitation-code', 'input')
    await view.fire('verify-invitation')
    expect(view.element('status').textContent).toContain('8 位邀请码')
  }
  expect(fetch).not.toHaveBeenCalled()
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
  expect(view.element('send-code').textContent).toContain('秒后重新获取')
  expect(view.timeout).toHaveBeenCalledWith(expect.any(Function), 1000)
})

it('站点未要求邮箱验证时隐藏验证码，且不会请求发送', async () => {
  const value = context()
  value.registration.mustVerifyEmailOnRegistration = false
  const fetch = vi.fn(async (url: string) =>
    response(url === base + '/session' ? { token: 'self-token' } : value),
  )
  const view = page(fetch)
  await settle()
  expect(view.element('email-verification').hidden).toBe(true)
  expect(view.element('emailCode').required).toBe(false)
  await view.fire('send-code')
  expect(fetch.mock.calls.map(([url]) => url)).not.toContain('/signup/send-email-code')
})

it('显示原生验证码校验错误，并允许更正邮箱后再发送', async () => {
  const fetch = vi.fn(async (url: string) => {
    if (url === base + '/session') return response({ token: 'self-token' })
    if (url === base + '/context') return response(context())
    return response({ errors: ['此邮箱不能用于当前注册'] }, 400)
  })
  const view = page(fetch)
  await settle()
  view.fill()
  await view.fire('send-code')
  expect(view.element('code-status').textContent).toBe('此邮箱不能用于当前注册')
  expect(view.element('send-code').disabled).toBe(false)
  await view.fire('email', 'input')
  expect(view.element('emailCode').value).toBe('')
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
  expect(view.element('registration-links').hidden).toBe(true)
  expect(view.element('registration-success').hidden).toBe(true)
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

it('注册成功后用立即登录替换页脚，10 秒后跳转到登录页', async () => {
  const fetch = fetchWith(async () =>
    response({ requestId, state: 'COMPLETED', currentAccountMatches: true }),
  )
  const view = page(fetch)
  await settle()
  view.fill()
  await view.fire('registration-form', 'submit')

  expect(view.element('registration-form').hidden).toBe(true)
  expect(view.element('registration-links').hidden).toBe(true)
  expect(view.element('registration-success').hidden).toBe(false)
  expect(view.element('success-login')).toHaveProperty('href', '/login')
  expect(view.element('login-countdown').textContent).toContain('10 秒后')

  view.elapse(1000)
  expect(view.element('login-countdown').textContent).toContain('9 秒后')
  view.elapse(8999)
  expect(view.replaceLocation).not.toHaveBeenCalled()
  view.elapse(1)
  expect(view.replaceLocation).toHaveBeenCalledExactlyOnceWith('/login')
})

it.each([true, false])('注册开关为 %s 时仍能核对原请求，且不会重调 signup', async (allowed) => {
  const fetch = fetchWith(
    async () => response({}),
    async () =>
      response({ requestId, state: 'COMPLETED', userCreated: true, currentAccountMatches: false }),
  )
  const view = page(fetch, `#${token}.${requestId}`, allowed)
  await settle()
  expect(fetch.mock.calls.map(([url]) => url)).toEqual([base + '/session', base + '/status'])
  expect(view.element('status').textContent).toContain('历史记录已完成')
  expect(view.element('status').textContent).toContain('当前账号身份未能匹配')
  expect(view.element('registration-form').hidden).toBe(true)
  expect(view.element('registration-success').hidden).toBe(true)
  expect(view.timeout).not.toHaveBeenCalled()
})

it.each([400, 429, 503])('明确入站拒绝和未知写入%s分别处理，不把503当未创建', async (status) => {
  const fetch = fetchWith(async () => response({ message: '无法完成请求' }, status))
  const view = page(fetch)
  await settle()
  view.fill()
  await view.fire('registration-form', 'submit')
  expect(view.element('registration-fields').disabled).toBe(status === 503)
  expect(view.element('check-result').hidden).toBe(status !== 503)
  expect(view.element('request-label').hidden).toBe(status !== 503)
  expect(view.element('registration-links').hidden).toBe(status === 503)
  expect(view.element('registration-success').hidden).toBe(true)
})
