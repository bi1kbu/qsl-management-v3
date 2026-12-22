import { readFileSync } from 'node:fs'
import { runInNewContext } from 'node:vm'
import { expect, it, vi } from 'vitest'

const resource = (name: string) =>
  readFileSync(new URL(`../../src/main/resources/${name}`, import.meta.url), 'utf8')
const script = resource('static/application-request.js')
const settle = () => new Promise((resolve) => setImmediate(resolve))
type TestEvent = { target: Element; key?: string; preventDefault: () => void; returnValue?: string }
class Element {
  children: Element[] = []
  textContent = ''
  className = ''
  value = ''
  type = ''
  name = ''
  hidden = false
  disabled = false
  checked = false
  valid = true
  href = ''
  src = ''
  target = ''
  rel = ''
  scrollHeight = 600
  dataset: Record<string, string> = {}
  listeners = new Map<string, ((event: TestEvent) => unknown)[]>()
  classList = {
    add: (...names: string[]) => {
      this.className = [...new Set([...this.className.split(' '), ...names])].join(' ')
    },
    toggle: (name: string, force: boolean) => {
      if (force) this.classList.add(name)
      else
        this.className = this.className
          .split(' ')
          .filter((value) => value !== name)
          .join(' ')
    },
  }
  constructor(public tagName = 'div') {}
  append(...nodes: Element[]) {
    this.children.push(...nodes)
  }
  replaceChildren(...nodes: Element[]) {
    this.children = nodes
    this.textContent = ''
  }
  addEventListener(event: string, callback: (event: TestEvent) => unknown) {
    this.listeners.set(event, [...(this.listeners.get(event) || []), callback])
  }
  setAttribute(_name: string, _value: string) {}
  reportValidity() {
    return this.valid
  }
  all(tag: string): Element[] {
    return this.children.flatMap((child) => [
      ...(child.tagName === tag ? [child] : []),
      ...child.all(tag),
    ])
  }
  get text(): string {
    return [this.textContent, ...this.children.map((child) => child.text)].join('\n')
  }
  set innerHTML(_value: string) {
    throw new Error('Unsafe HTML rendering')
  }
}
const design = (ref = 'd'.repeat(64)) => ({
  ref,
  name: '测试卡款',
  version: '2026',
  capacity: 2,
  image: { url: 'javascript:unsafe()', unavailableReason: null },
  available: 8,
})
const qso = (ref: string) => ({
  ref,
  fields: {
    stationCallsign: 'BI1KBU',
    call: 'BG1ABC',
    qsoDate: '2026-11-11',
    timeOn: '08:30:00',
    freq: '14.250',
    mode: 'SSB',
    band: '20m',
    qth: '公开地点',
  },
  canApply: true,
  reason: null,
})
const receipt = {
  applicationId: 'INTERNAL_APPLICATION',
  submittedAt: '2026-11-11T08:40:00Z',
  state: 'PENDING',
  preparationPending: false,
  auditPending: false,
}
type Handler = (action: string, body: Record<string, any>) => unknown | Promise<unknown>
const response = (data: unknown, status = 200) => ({
  ok: status >= 200 && status < 300,
  status,
  json: async () => data,
})

function page(
  kind: 'EYEBALL' | 'QSL' = 'EYEBALL',
  verificationRequired = false,
  handler?: Handler,
  search = '',
) {
  const nodes = new Map<string, Element>()
  const html = resource(kind === 'EYEBALL' ? 'application-online.html' : 'application-qsl.html')
  for (const match of html.matchAll(/<([a-z]+)[^>]*\bid="([^"]+)"[^>]*>/g)) {
    const node = new Element(match[1])
    node.hidden = /\bhidden\b/.test(match[0])
    node.disabled = /\bdisabled\b/.test(match[0])
    node.className = /class="([^"]*)"/.exec(match[0])?.[1] || ''
    nodes.set(match[2], node)
  }
  const element = (id: string) => {
    const node = nodes.get(id)
    if (!node) throw new Error(`Missing real HTML element ${id}`)
    return node
  }
  element('route').value = 'DIRECT'
  const body = new Element('body')
  body.dataset.kind = kind
  const events = new Element()
  const postMessage = vi.fn()
  const confirm = vi.fn(() => Promise.resolve(true))
  let identityNumber = 0
  const randomUUID = vi.fn(
    () => `00000000-0000-4000-8000-${String(++identityNumber).padStart(12, '0')}`,
  )
  const fetch = vi.fn(async (url: string, options: { body: string }) => {
    const action = url.replace('/apis/api.qsl.halo.run/v1alpha1/public-applications/', '')
    const input = JSON.parse(options.body)
    const overridden = await handler?.(action, input)
    if (overridden !== undefined) return overridden
    if (action === 'entry')
      return response({
        callsignId: 'resolved-scope',
        call: 'BI1KBU',
        maxEyeballDesigns: 2,
        verificationRequired,
        receiving: {
          recipient: '本站',
          addressLine2: '本站公开地址',
          country: null,
          postalCode: null,
          phone: null,
          email: 'station@example.test',
        },
        receivingEn: {
          recipient: 'English recipient',
          addressLine1: 'London',
          addressLine2: 'English address <script>text</script>',
          country: 'English country',
          postalCode: 'EN-123',
          phone: '+44 123',
          email: 'english@example.test',
        },
      })
    if (action === 'designs') return response({ items: [design(), design('e'.repeat(64))] })
    if (action === 'qsos')
      return response({
        call: 'BG1ABC',
        items: [qso(input.page === 1 ? 'a'.repeat(64) : 'b'.repeat(64))],
        page: input.page,
        size: 20,
        total: 21,
      })
    if (action === 'online-callsign') return response({ requiresSubject: false })
    if (action === 'bureaus')
      return response({
        items: [
          {
            id: 'PRIVATE_BUREAU_ID',
            name: '公开卡片局',
            country: null,
            recipient: '收件名称',
            addressLine2: '中转地址',
            postalCode: null,
          },
        ],
        page: input.page,
        size: 20,
        total: 1,
      })
    if (action === 'email/send') return response({ expiresAt: '2026-11-11T08:50:00Z' })
    if (action === 'email/verify')
      return response({ proof: 'PRIVATE_PROOF', expiresAt: '2026-11-11T08:50:00Z' })
    if (action === 'submit') return response(receipt)
    throw new Error(`Unexpected endpoint ${action}`)
  })
  runInNewContext(script, {
    document: {
      body,
      documentElement: { scrollHeight: 600 },
      getElementById: element,
      createElement: (tag: string) => new Element(tag),
    },
    window: {
      location: { href: `https://radio.example/online_eyeball${search}`, search },
      parent: { postMessage },
      qslConfirm: confirm,
      addEventListener: events.addEventListener.bind(events),
    },
    fetch,
    URL,
    URLSearchParams,
    btoa: (value: string) => Buffer.from(value, 'binary').toString('base64'),
    crypto: { randomUUID, getRandomValues: (value: Uint8Array) => value.fill(identityNumber + 1) },
  })
  async function fireNode(node: Element, event = 'click', bubble = false) {
    const value = { target: node, preventDefault: vi.fn() }
    for (const callback of node.listeners.get(event) || []) await callback(value)
    if (bubble)
      for (const callback of element('request-form').listeners.get(event) || [])
        await callback(value)
    await settle()
  }
  const fire = (id: string, event = 'click') =>
    fireNode(element(id), event, ['input', 'change'].includes(event) && id !== 'request-form')
  function fill() {
    for (const [id, value] of Object.entries({
      call: 'BG1ABC',
      recipient: '申请人',
      'address-line1': '北京市海淀区',
      'address-line2': '私人收件地址',
      email: 'visitor@example.test',
    }))
      element(id).value = value
  }
  async function chooseOnline(index = 0) {
    const input = element('design-options').all('input')[index]
    input.checked = true
    await fireNode(input, 'change')
  }
  const requests = (action: string) =>
    fetch.mock.calls
      .filter(([url]) => url.endsWith(`/${action}`))
      .map(([, init]) => JSON.parse(init.body))
  return {
    element,
    nodes,
    fire,
    fireNode,
    fill,
    chooseOnline,
    requests,
    fetch,
    randomUUID,
    confirm,
    postMessage,
    body,
  }
}

it('固定首次解析的实例，两个页面始终有必填通知邮箱，资源保留各自旧版视觉', async () => {
  const view = page('EYEBALL', false, undefined, '?callsignId=explicit-scope&cs=BG1ABC&r=预填留言')
  await settle()
  expect(view.requests('entry')[0]).toEqual({ callsignId: 'explicit-scope', kind: 'EYEBALL' })
  expect(view.requests('designs')[0]).toEqual({ callsignId: 'resolved-scope', kind: 'EYEBALL' })
  expect(view.element('verification').hidden).toBe(true)
  expect(view.element('call').value).toBe('BG1ABC')
  expect(view.element('message').value).toBe('预填留言')
  for (const kind of ['online', 'qsl'])
    expect(resource(`application-${kind}.html`)).toMatch(/id="email"[^>]*required[^>]*type="email"/)
  expect(resource('static/application-online.css')).toContain('max-width: 860px')
  expect(resource('static/application-online.css')).toContain('@media (max-width: 640px)')
  expect(resource('static/application-qsl.css')).toContain('max-width: 1080px')
  expect(resource('static/application-qsl.css')).toContain('@media (max-width: 700px)')
  expect(view.element('design-options').all('img')).toHaveLength(0)
})

it('眼球申请使用新引用与安全32字节token，成功只展示专属链接而非内部编号', async () => {
  const view = page()
  await settle()
  view.fill()
  await view.chooseOnline()
  await view.fire('request-form', 'submit')
  const submitted = view.requests('submit')[0]
  expect(submitted.callsignId).toBe('resolved-scope')
  expect(submitted.verificationProof).toBeNull()
  expect(submitted.application).not.toHaveProperty('callSubject')
  expect(submitted.application).toMatchObject({
    kind: 'EYEBALL',
    call: 'BG1ABC',
    email: 'visitor@example.test',
    selections: [{ qsoRef: null, designRef: 'd'.repeat(64) }],
    delivery: {
      route: 'DIRECT',
      contact: { recipient: '申请人', addressLine1: '北京市海淀区', addressLine2: '私人收件地址' },
    },
  })
  expect(submitted.application.progressToken).toMatch(/^[A-Za-z0-9_-]{43}$/)
  expect(Buffer.from(submitted.application.progressToken, 'base64url')).toHaveLength(32)
  expect(view.element('success').text).not.toContain('INTERNAL_APPLICATION')
  expect(view.element('success').all('a')[0].href).toBe(
    `/apis/api.qsl.halo.run/v1alpha1/application-progress#INTERNAL_APPLICATION/${submitted.application.progressToken}`,
  )
  expect(view.element('success').all('a')[0].target).toBe('_blank')
  expect(view.element('success').text).not.toContain('私人收件地址')
  const details = view
    .element('success')
    .all('p')
    .map((node) => node.text)
  expect(details).toContain('本站\n本站公开地址\nstation@example.test')
  expect(details).toContain(
    'English recipient\nLondon\nEnglish address <script>text</script>\nEnglish country\nEN-123\n+44 123\nenglish@example.test',
  )
  expect(
    view
      .element('success')
      .all('h4')
      .map((node) => node.text),
  ).toEqual(['中文收件资料', '英文收件资料'])
})

it('服务端无法推导线上换卡呼号时显示执照呼号并同时提交实际呼号', async () => {
  const view = page('EYEBALL', false, (action) =>
    action === 'online-callsign' ? response({ requiresSubject: true }) : undefined,
  )
  await settle()
  view.fill()
  view.element('call').value = 'EA8/BI1KBU/P'
  await view.chooseOnline()

  expect(view.element('call-subject-field').hidden).toBe(true)
  await view.fire('request-form', 'submit')
  expect(view.requests('online-callsign')).toEqual([
    { callsignId: 'resolved-scope', call: 'EA8/BI1KBU/P' },
  ])
  expect(view.element('call-subject-field').hidden).toBe(false)
  expect(view.element('call-subject').disabled).toBe(false)
  expect(view.requests('submit')).toEqual([])

  view.element('call-subject').value = 'BI1KBU'
  await view.fire('request-form', 'submit')
  expect(view.requests('online-callsign')).toHaveLength(1)
  expect(view.requests('submit')[0].application).toMatchObject({
    call: 'EA8/BI1KBU/P',
    callSubject: 'BI1KBU',
  })
})

it('更正线上换卡呼号后，旧核对响应不会显示执照呼号输入', async () => {
  let finish: ((value: unknown) => void) | undefined
  const view = page('EYEBALL', false, (action, input) => {
    if (action === 'online-callsign' && input.call === 'EA8/BI1KBU/P') {
      return new Promise((resolve) => {
        finish = resolve
      })
    }
  })
  await settle()
  view.fill()
  view.element('call').value = 'EA8/BI1KBU/P'
  await view.fire('call', 'change')
  view.element('call').value = 'BG1ABC/P'
  await view.fire('call', 'input')
  await view.fire('call', 'change')
  finish?.(response({ requiresSubject: true }))
  await settle()
  expect(view.element('call-subject-field').hidden).toBe(true)
  await view.chooseOnline()
  await view.fire('request-form', 'submit')
  expect(view.requests('submit')[0].application.call).toBe('BG1ABC/P')
  expect(view.requests('submit')[0].application).not.toHaveProperty('callSubject')
})

it('补填执照呼号后清除必填提示，再显示独立的卡款校验', async () => {
  const view = page('EYEBALL', false, (action) =>
    action === 'online-callsign' ? response({ requiresSubject: true }) : undefined,
  )
  await settle()
  view.fill()
  view.element('call').value = 'EA8/BI1KBU/P'
  await view.fire('request-form', 'submit')
  expect(view.element('call-status').text).toBe('请填写执照呼号。')
  view.element('call-subject').value = 'BI1KBU'
  await view.fire('call-subject', 'input')
  expect(view.element('call-status').hidden).toBe(true)
  await view.fire('request-form', 'submit')
  expect(view.element('submit-status').text).toContain('请选择卡款')
  expect(view.requests('submit')).toEqual([])
})

it.each(['卡款仍在重读', '卡片局已经重读'])(
  '呼号核对期间%s时暂停提交并允许再次提交',
  async (scenario) => {
    const reloadDesigns = scenario === '卡款仍在重读'
    let finishCall: ((value: unknown) => void) | undefined
    let finishDesigns: ((value: unknown) => void) | undefined
    let designReads = 0
    const view = page('EYEBALL', false, (action) => {
      if (action === 'online-callsign')
        return new Promise((resolve) => {
          finishCall = resolve
        })
      if (reloadDesigns && action === 'designs' && ++designReads > 1) {
        return new Promise((resolve) => {
          finishDesigns = resolve
        })
      }
    })
    await settle()
    view.fill()
    await view.chooseOnline()
    if (!reloadDesigns) {
      view.element('route').value = 'BUREAU'
      await view.fire('route', 'change')
      await view.fire('bureau-search')
      await view.fireNode(view.element('bureau-options').all('input')[0], 'change')
    }

    const firstSubmit = view.fire('request-form', 'submit')
    await settle()
    expect(finishCall).toBeDefined()
    await view.fire(reloadDesigns ? 'reload-designs' : 'bureau-search')
    finishCall?.(response({ requiresSubject: false }))
    await firstSubmit
    expect(view.requests('submit')).toEqual([])
    expect(view.element('submit-status').text).toContain('请核对当前选择后重新提交')

    if (reloadDesigns) {
      finishDesigns?.(response({ items: [design('e'.repeat(64))] }))
      await settle()
      await view.chooseOnline()
    }
    await view.fire('request-form', 'submit')
    expect(view.requests('submit')).toHaveLength(1)
    if (reloadDesigns) {
      expect(view.requests('submit')[0].application.selections[0].designRef).toBe('e'.repeat(64))
    }
  },
)

it('验证码默认开关由entry决定，发送与验证绑定同一申请身份且不发送sourceIp', async () => {
  const view = page('EYEBALL', true)
  await settle()
  view.fill()
  await view.chooseOnline()
  await view.fire('request-form', 'submit')
  expect(view.requests('submit')).toHaveLength(0)
  expect(view.element('submit-status').text).toContain('先验证')
  await view.fire('send-code')
  view.element('email-code').value = '123456'
  await view.fire('verify-code')
  view.element('address-line2').value = '验证后修改地址'
  await view.fire('address-line2', 'input')
  await view.chooseOnline(1)
  await view.fire('request-form', 'submit')
  const sent = view.requests('email/send')[0]
  const verified = view.requests('email/verify')[0]
  const submitted = view.requests('submit')[0]
  expect(sent).toMatchObject({
    callsignId: 'resolved-scope',
    kind: 'EYEBALL',
    email: 'visitor@example.test',
  })
  expect(sent).not.toHaveProperty('sourceIp')
  expect(verified).toEqual({ ...sent, code: '123456' })
  expect(submitted.verificationProof).toBe('PRIVATE_PROOF')
  expect(submitted.application.requestId).toBe(sent.requestId)
  expect(submitted.application.progressToken).toBe(sent.progressToken)
  expect(submitted.application.delivery.contact.addressLine2).toBe('验证后修改地址')
  expect(submitted.application.selections).toHaveLength(2)
  expect(view.randomUUID).toHaveBeenCalledTimes(1)
})

it('更换邮箱清除验证和身份，未重新验证不能提交', async () => {
  const view = page('EYEBALL', true)
  await settle()
  view.fill()
  await view.chooseOnline()
  await view.fire('send-code')
  view.element('email-code').value = '123456'
  await view.fire('verify-code')
  view.element('email').value = 'changed@example.test'
  await view.fire('email', 'input')
  await view.fire('request-form', 'submit')
  expect(view.requests('submit')).toHaveLength(0)
  expect(view.element('verification-status').text).toContain('邮箱已修改')
  await view.fire('send-code')
  expect(view.requests('email/send')[1].requestId).not.toBe(
    view.requests('email/send')[0].requestId,
  )
  expect(view.requests('email/send')[1].email).toBe('changed@example.test')
})

it.each([
  ['EYEBALL', 'reload-entry'],
  ['EYEBALL', 'reload-designs'],
  ['QSL', 'reload-entry'],
  ['QSL', 'reload-designs'],
] as const)('%s取消%s保留已填资料、通联与卡款及正式局选择', async (kind, reload) => {
  const view = page(kind)
  await settle()
  view.fill()
  view.element('message').value = '请保留这条留言'
  if (kind === 'EYEBALL') await view.chooseOnline()
  else {
    await view.fire('qso-search')
    await view.fireNode(view.element('qso-rows').all('input')[0], 'change')
    await view.fireNode(
      view
        .element('qso-rows')
        .all('input')
        .find((node) => node.type === 'radio')!,
      'change',
    )
  }
  view.element('route').value = 'BUREAU'
  await view.fire('route', 'change')
  view.element('bureau-query').value = '中国'
  await view.fire('bureau-search')
  await view.fireNode(view.element('bureau-options').all('input')[0], 'change')
  const values = Array.from(view.nodes, ([id, node]) => [id, node.value])
  const choices = view.element(kind === 'EYEBALL' ? 'design-options' : 'qso-rows')
  const selected = choices.all('input').map((node) => node.checked)
  const requestCount = view.fetch.mock.calls.length
  view.confirm.mockResolvedValue(false)

  await view.fire(reload)

  expect(view.confirm).toHaveBeenCalledTimes(1)
  expect(view.fetch).toHaveBeenCalledTimes(requestCount)
  expect(Array.from(view.nodes, ([id, node]) => [id, node.value])).toEqual(values)
  expect(choices.all('input').map((node) => node.checked)).toEqual(selected)
  expect(view.element('fields').disabled).toBe(false)
  await view.fire('request-form', 'submit')
  expect(view.requests('submit')[0].application).toMatchObject({
    message: '请保留这条留言',
    delivery: { route: 'BUREAU', bureauId: 'PRIVATE_BUREAU_ID' },
    selections: [{ qsoRef: kind === 'EYEBALL' ? null : 'a'.repeat(64), designRef: 'd'.repeat(64) }],
  })
})

it.each(['reload-entry', 'reload-designs'])(
  '%s等待确认时不读取，重复触发在确认后只重读一次',
  async (reload) => {
    const view = page()
    await settle()
    view.fill()
    await view.chooseOnline()
    let finish: ((confirmed: boolean) => void) | undefined
    view.confirm.mockResolvedValue(false).mockReturnValueOnce(
      new Promise<boolean>((resolve) => {
        finish = resolve
      }),
    )
    const requestCount = view.fetch.mock.calls.length
    const first = view.fire(reload)
    const repeated = view.fire(reload)
    await settle()
    expect(view.confirm).toHaveBeenCalledTimes(2)
    expect(view.fetch).toHaveBeenCalledTimes(requestCount)
    expect(view.element('design-options').all('input')[0].checked).toBe(true)

    finish?.(true)
    await Promise.all([first, repeated])
    await settle()

    expect(view.requests('entry')).toHaveLength(reload === 'reload-entry' ? 2 : 1)
    expect(view.requests('designs')).toHaveLength(2)
    expect(
      view
        .element('design-options')
        .all('input')
        .every((node) => !node.checked),
    ).toBe(true)
  },
)

it('验证码不是6位时不调用验证接口，服务失败显示错误而不伪造已验证', async () => {
  const view = page('EYEBALL', true, (action) =>
    action === 'email/verify' ? response({ message: '验证码已失效' }, 400) : undefined,
  )
  await settle()
  view.fill()
  await view.chooseOnline()
  view.element('email-code').value = '123'
  await view.fire('verify-code')
  expect(view.requests('email/verify')).toHaveLength(0)
  view.element('email-code').value = '123456'
  await view.fire('verify-code')
  expect(view.element('verification-status').text).toContain('验证码已失效')
  await view.fire('request-form', 'submit')
  expect(view.requests('submit')).toHaveLength(0)
})

it('未知提交锁定原命令，核对不会采用后改字段、生成新身份或自动重发', async () => {
  let attempts = 0
  const view = page('EYEBALL', false, (action) => {
    if (action === 'submit' && ++attempts === 1) throw new Error('PRIVATE_FAILURE')
    return undefined
  })
  await settle()
  view.fill()
  await view.chooseOnline()
  await view.fire('request-form', 'submit')
  expect(view.requests('submit')).toHaveLength(1)
  expect(view.element('fields').disabled).toBe(true)
  expect(view.element('verify-submission').hidden).toBe(false)
  expect(view.element('verify-submission').disabled).toBe(false)
  expect(view.element('submit-status').text).not.toContain('PRIVATE_FAILURE')
  view.element('address-line2').value = '不能替换原命令'
  await view.fire('address-line2', 'input')
  await view.fire('reload-entry')
  await view.fire('request-form', 'submit')
  expect(view.requests('entry')).toHaveLength(1)
  expect(view.requests('submit')).toHaveLength(1)
  await view.fire('verify-submission')
  expect(view.requests('submit')[1]).toEqual(view.requests('submit')[0])
  expect(view.randomUUID).toHaveBeenCalledTimes(1)
})

it('明确拒绝后修改原输入会生成新请求身份，原样重放则保留身份', async () => {
  const view = page('EYEBALL', false, (action) =>
    action === 'submit' ? response({ message: '请核对资料' }, 400) : undefined,
  )
  await settle()
  view.fill()
  await view.chooseOnline()
  await view.fire('request-form', 'submit')
  await view.fire('request-form', 'submit')
  expect(view.requests('submit')[1]).toEqual(view.requests('submit')[0])
  view.element('address-line2').value = '新的地址'
  await view.fire('address-line2', 'input')
  await view.fire('request-form', 'submit')
  expect(view.requests('submit')[2].application.requestId).not.toBe(
    view.requests('submit')[0].application.requestId,
  )
  expect(view.requests('submit')[2].application.progressToken).not.toBe(
    view.requests('submit')[0].application.progressToken,
  )
})

it('未知提交核对遇到429时保留原命令与邮箱验证，等待后仍用同一请求核对成功', async () => {
  let attempts = 0
  const view = page('EYEBALL', true, (action) => {
    if (action !== 'submit') return undefined
    attempts++
    if (attempts === 1) throw new Error('response lost after save')
    if (attempts === 2) return response({ message: '请求过于频繁' }, 429)
    return response(receipt)
  })
  await settle()
  view.fill()
  await view.chooseOnline()
  await view.fire('send-code')
  view.element('email-code').value = '123456'
  await view.fire('verify-code')
  await view.fire('request-form', 'submit')
  const original = view.requests('submit')[0]
  expect(original.verificationProof).toBe('PRIVATE_PROOF')
  await view.fire('verify-submission')
  expect(view.element('fields').disabled).toBe(true)
  expect(view.element('verify-submission').hidden).toBe(false)
  expect(view.element('verify-submission').disabled).toBe(false)
  expect(view.element('submit-status').text).toContain('稍后')
  expect(view.element('address-line2').value).toBe(
    original.application.delivery.contact.addressLine2,
  )
  expect(view.element('email').value).toBe(original.application.email)
  await view.fire('request-form', 'submit')
  await view.fire('send-code')
  await view.fire('reload-entry')
  expect(view.requests('submit')).toHaveLength(2)
  expect(view.requests('email/send')).toHaveLength(1)
  expect(view.requests('entry')).toHaveLength(1)
  await view.fire('verify-submission')
  expect(view.requests('submit')).toEqual([original, original, original])
  expect(view.randomUUID).toHaveBeenCalledTimes(1)
  expect(view.element('success').hidden).toBe(false)
  expect(view.element('request-form').hidden).toBe(true)
})

it('QSL使用服务端呼号翻页和提交，并保留逐条通联的公开引用', async () => {
  const view = page('QSL')
  await settle()
  view.fill()
  view.element('call').value = 'bg1abc/p'
  await view.fire('qso-search')
  expect(view.requests('qsos')[0].call).toBe('bg1abc/p')
  expect(view.element('call').value).toBe('BG1ABC')
  await view.fireNode(
    view
      .element('qso-rows')
      .all('input')
      .find((node) => node.type === 'checkbox')!,
    'change',
  )
  await view.fireNode(
    view
      .element('qso-rows')
      .all('input')
      .find((node) => node.type === 'radio')!,
    'change',
  )
  await view.fire('qso-next')
  await view.fireNode(
    view
      .element('qso-rows')
      .all('input')
      .find((node) => node.type === 'checkbox')!,
    'change',
  )
  await view.fireNode(
    view
      .element('qso-rows')
      .all('input')
      .find((node) => node.type === 'radio')!,
    'change',
  )
  expect(view.element('selection-summary').text).toContain('2 条通联')
  await view.fire('request-form', 'submit')
  expect(view.requests('submit')[0].application.call).toBe('BG1ABC')
  expect(view.requests('submit')[0].application.selections).toEqual([
    { qsoRef: 'a'.repeat(64), designRef: 'd'.repeat(64) },
    { qsoRef: 'b'.repeat(64), designRef: 'd'.repeat(64) },
  ])
  expect(view.element('qso-rows').text).not.toContain('b'.repeat(64))
  expect(view.requests('qsos')[1]).toMatchObject({
    callsignId: 'resolved-scope',
    call: 'BG1ABC',
    page: 2,
    size: 20,
  })
})

it('重新查询QSO失败后仍保留已显示的通联和卡款选择，可提交原选择', async () => {
  let queries = 0
  const view = page('QSL', false, (action) => {
    if (action === 'qsos' && ++queries > 1) return response({}, 503)
  })
  await settle()
  view.fill()
  await view.fire('qso-search')
  await view.fireNode(
    view
      .element('qso-rows')
      .all('input')
      .find((node) => node.type === 'checkbox')!,
    'change',
  )
  await view.fireNode(
    view
      .element('qso-rows')
      .all('input')
      .find((node) => node.type === 'radio')!,
    'change',
  )
  await view.fire('qso-search')
  expect(view.element('qso-status').text).toContain('暂时无法完成')
  expect(view.element('selection-summary').text).toContain('1 条通联')
  expect(
    view
      .element('qso-rows')
      .all('input')
      .find((node) => node.type === 'checkbox')?.checked,
  ).toBe(true)
  expect(
    view
      .element('qso-rows')
      .all('input')
      .find((node) => node.type === 'radio')?.checked,
  ).toBe(true)
  await view.fire('request-form', 'submit')
  expect(view.requests('submit')[0]?.application.selections).toEqual([
    { qsoRef: 'a'.repeat(64), designRef: 'd'.repeat(64) },
  ])
})

it.each(['14.250', null])(
  '公开QSO显示实际完整双方呼号、波段和模式，频率为%s时不猜测',
  async (freq) => {
    const item = qso('a'.repeat(64))
    const fields = { ...item.fields, stationCallsign: 'BI1KBU/P', call: 'BG1ABC/P', freq }
    const view = page('QSL', false, (action) =>
      action === 'qsos'
        ? response({ call: 'BG1ABC', items: [{ ...item, fields }], page: 1, size: 20, total: 1 })
        : undefined,
    )
    await settle()
    view.fill()
    view.element('call').value = 'BG1ABC/P'
    await view.fire('qso-search')
    const visible = view.element('qso-rows').text
    expect(visible).toContain('BI1KBU/P')
    expect(visible).toContain('BG1ABC/P')
    expect(visible).toContain('20m')
    expect(visible).toContain('SSB')
    expect(visible).toContain(freq || '—')
  },
)

it('输入新呼号后旧QSO查询响应不能写回表单', async () => {
  let finish: ((value: unknown) => void) | undefined
  const view = page('QSL', false, (action) =>
    action === 'qsos'
      ? new Promise((resolve) => {
          finish = resolve
        })
      : undefined,
  )
  await settle()
  view.fill()
  await view.fire('qso-search')
  view.element('call').value = 'NEW1CALL'
  await view.fire('call', 'input')
  finish?.(response({ call: 'BG1ABC', items: [qso('old-ref')], page: 1, size: 20, total: 1 }))
  await settle()
  expect(view.element('qso-rows').children).toHaveLength(0)
  expect(view.element('qso-search').disabled).toBe(false)
  expect(view.element('qso-status').text).toContain('呼号已修改')
})

it('正式局公开查询用固定实例，选择值不显示为内部编号', async () => {
  const view = page()
  await settle()
  view.fill()
  await view.chooseOnline()
  view.element('route').value = 'BUREAU'
  await view.fire('route', 'change')
  view.element('bureau-query').value = '中国'
  await view.fire('bureau-search')
  expect(view.requests('bureaus')[0]).toEqual({
    callsignId: 'resolved-scope',
    kind: 'EYEBALL',
    query: '中国',
    page: 1,
    size: 20,
  })
  expect(view.element('bureau-options').text).not.toContain(' · null')
  expect(view.element('bureau-options').text).not.toContain('PRIVATE_BUREAU_ID')
  await view.fireNode(view.element('bureau-options').all('input')[0], 'change')
  await view.fire('request-form', 'submit')
  expect(view.requests('submit')[0].application.delivery).toEqual({
    route: 'BUREAU',
    contact: null,
    bureauId: 'PRIVATE_BUREAU_ID',
    proposedBureau: null,
  })
})

it('新局四必填字段完整进入独立delivery，通知邮箱不随路线改变', async () => {
  const view = page()
  await settle()
  view.fill()
  await view.chooseOnline()
  view.element('route').value = 'PROPOSED_BUREAU'
  await view.fire('route', 'change')
  for (const [id, value] of Object.entries({
    name: '新局',
    country: '中国',
    recipient: '收件人',
    'address-line1': '北京市',
    'address-line2': '公开中转地址',
    email: 'bureau@example.test',
  }))
    view.element(`proposal-${id}`).value = value
  await view.fire('request-form', 'submit')
  expect(view.requests('submit')[0].application).toMatchObject({
    email: 'visitor@example.test',
    delivery: {
      route: 'PROPOSED_BUREAU',
      contact: null,
      bureauId: null,
      proposedBureau: {
        name: '新局',
        country: '中国',
        recipient: '收件人',
        addressLine1: '北京市',
        addressLine2: '公开中转地址',
        email: 'bureau@example.test',
      },
    },
  })
  expect(view.element('direct-fields').disabled).toBe(true)
  for (const id of ['name', 'country', 'recipient', 'address-line2'])
    expect(resource('application-online.html')).toMatch(
      new RegExp(`id="proposal-${id}"[^>]*required`),
    )
})

it('线上embed只发送高度和eid，QSL页不新增线上embed状态', async () => {
  const view = page('EYEBALL', false, undefined, '?embed=1&eid=frame-one&cs=BG1ABC')
  await settle()
  expect(view.body.className).toContain('qsl-embed')
  expect(view.postMessage).toHaveBeenCalled()
  for (const [message, target] of view.postMessage.mock.calls) {
    expect(message).toEqual({ type: 'qsl-card-height', embedId: 'frame-one', height: 600 })
    expect(target).toBe('*')
  }
  const qslView = page('QSL', false, undefined, '?embed=1&eid=qsl')
  await settle()
  expect(qslView.postMessage).not.toHaveBeenCalled()
})

it('父页面仅接受对应iframe实际origin、source及eid的高度消息', () => {
  const listeners: ((event: unknown) => void)[] = []
  const iframe = {
    dataset: { qslEmbedId: 'expected' },
    src: 'https://forms.example/online_eyeball',
    contentWindow: {},
    style: { height: '' },
  }
  runInNewContext(resource('static/application-embed.js'), {
    URL,
    window: {
      location: { href: 'https://blog.example/article' },
      addEventListener: (_event: string, listener: (event: unknown) => void) =>
        listeners.push(listener),
    },
    document: { querySelectorAll: () => [iframe] },
  })
  const receive = listeners[0]
  const data = { type: 'qsl-card-height', embedId: 'expected', height: 820 }
  receive({ data, origin: 'https://wrong.example', source: iframe.contentWindow })
  receive({ data, origin: 'https://forms.example', source: {} })
  receive({
    data: { ...data, embedId: 'wrong' },
    origin: 'https://forms.example',
    source: iframe.contentWindow,
  })
  expect(iframe.style.height).toBe('')
  receive({ data, origin: 'https://forms.example', source: iframe.contentWindow })
  expect(iframe.style.height).toBe('820px')
})

it('入口读取失败明确显示，不能当作可用空结果继续提交', async () => {
  const view = page('EYEBALL', false, (action) =>
    action === 'entry' ? response({ message: 'PRIVATE_STORAGE_ERROR' }, 503) : undefined,
  )
  await settle()
  expect(view.element('fields').disabled).toBe(true)
  expect(view.element('page-status').text).not.toContain('PRIVATE_STORAGE_ERROR')
  expect(view.requests('designs')).toHaveLength(0)
})

it.each(['EYEBALL', 'QSL'] as const)(
  '%s 冷却显示服务端允许时间并以原请求核对自动批准结果',
  async (kind) => {
    let attempts = 0
    const view = page(kind, false, (action) => {
      if (action !== 'submit') return undefined
      attempts++
      if (attempts === 1)
        return response(
          {
            status: 429,
            code: 'APPLICATION_COOLDOWN',
            message: '此呼号仍在再次申请间隔内。',
            retryAt: '2026-12-08T08:45:00Z',
            retryAfterSeconds: 300,
          },
          429,
        )
      return response({ ...receipt, state: 'APPROVED' })
    })
    await settle()
    view.fill()
    if (kind === 'EYEBALL') await view.chooseOnline()
    else {
      await view.fire('qso-search')
      await view.fireNode(
        view
          .element('qso-rows')
          .all('input')
          .find((node) => node.type === 'checkbox')!,
        'change',
      )
      await view.fireNode(
        view
          .element('qso-rows')
          .all('input')
          .find((node) => node.type === 'radio')!,
        'change',
      )
    }
    await view.fire('request-form', 'submit')
    const original = view.requests('submit')[0]
    expect(view.element('submit-status').text).toContain('再次申请间隔')
    expect(view.element('submit-status').text).toContain('2026-12-08 08:45:00 UTC')
    expect(view.element('submit-status').text).not.toContain('操作过于频繁')
    expect(view.element('fields').disabled).toBe(true)
    await view.fire('request-form', 'submit')
    expect(view.requests('submit')).toHaveLength(1)
    await view.fire('verify-submission')
    expect(view.requests('submit')).toEqual([original, original])
    expect(view.randomUUID).toHaveBeenCalledTimes(1)
    expect(view.element('success').text).toContain('审核通过')
    expect(view.element('success').text).not.toContain('待审核')
  },
)

it('专用冷却错误的无效时间不伪造截止，仍保留原申请内容', async () => {
  const view = page('EYEBALL', false, (action) =>
    action === 'submit'
      ? response(
          {
            status: 429,
            code: 'APPLICATION_COOLDOWN',
            message: '尚在申请间隔内。',
            retryAt: 'invalid-private-content',
            retryAfterSeconds: 'unknown',
          },
          429,
        )
      : undefined,
  )
  await settle()
  view.fill()
  await view.chooseOnline()
  await view.fire('request-form', 'submit')
  expect(view.element('submit-status').text).toContain('尚在申请间隔内')
  expect(view.element('submit-status').text).not.toContain('invalid-private-content')
  expect(view.element('submit-status').text).not.toContain('可再次申请时间')
  expect(view.element('fields').disabled).toBe(true)
  expect(view.element('verify-submission').hidden).toBe(false)
})

it('自动审核待核对只显示白名单提示，并保留原请求身份供核对', async () => {
  let attempts = 0
  const view = page('EYEBALL', false, (action) => {
    if (action !== 'submit') return undefined
    attempts++
    return attempts === 1
      ? response({ code: 'APPLICATION_REVIEW_PENDING', message: 'PRIVATE_INTERNAL_DETAIL' }, 503)
      : response({ ...receipt, state: 'APPROVED' })
  })
  await settle()
  view.fill()
  await view.chooseOnline()
  await view.fire('request-form', 'submit')
  const original = view.requests('submit')[0]
  expect(view.element('submit-status').text).toContain('申请已受理，自动审核结果待核对')
  expect(view.element('submit-status').text).not.toContain('PRIVATE_INTERNAL_DETAIL')
  expect(view.element('fields').disabled).toBe(true)
  await view.fire('verify-submission')
  expect(view.requests('submit')).toEqual([original, original])
  expect(view.randomUUID).toHaveBeenCalledTimes(1)
  expect(view.element('success').text).toContain('审核通过')
})

it('普通 503 不显示任意底层消息，也不推断已经受理', async () => {
  const view = page('EYEBALL', false, (action) =>
    action === 'submit'
      ? response({ code: 'PRIVATE_INTERNAL_CODE', message: 'PRIVATE_INTERNAL_DETAIL' }, 503)
      : undefined,
  )
  await settle()
  view.fill()
  await view.chooseOnline()
  await view.fire('request-form', 'submit')
  expect(view.element('submit-status').text).toContain('提交结果暂未确认')
  expect(view.element('submit-status').text).not.toContain('申请已受理')
  expect(view.element('submit-status').text).not.toContain('PRIVATE_INTERNAL')
  expect(view.element('fields').disabled).toBe(true)
})
