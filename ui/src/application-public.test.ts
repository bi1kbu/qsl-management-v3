import { readFileSync } from 'node:fs'
import { runInNewContext } from 'node:vm'
import { expect, it, vi } from 'vitest'

const resource = (name: string) =>
  readFileSync(new URL(`../../src/main/resources/${name}`, import.meta.url), 'utf8')
const script = resource('static/application-public.js')
const token = 't'.repeat(43)
type Event = { key?: string; preventDefault: () => void; returnValue?: string }

// Minimal DOM surface for exercising the shipped static script without a browser or network.
class Element {
  children: Element[] = []
  textContent = ''
  className = ''
  value = ''
  hidden = false
  disabled = false
  checked = false
  type = ''
  name = ''
  valid = true
  listeners = new Map<string, ((event: Event) => unknown)[]>()
  constructor(public tagName = 'div') {}
  append(...children: Element[]) {
    this.children.push(...children)
  }
  replaceChildren(...children: Element[]) {
    this.children = children
  }
  addEventListener(name: string, handler: (event: Event) => unknown) {
    this.listeners.set(name, [...(this.listeners.get(name) || []), handler])
  }
  reportValidity() {
    return this.valid
  }
  querySelectorAll(tag: string): Element[] {
    return this.children.flatMap((child) => [
      ...(child.tagName === tag ? [child] : []),
      ...child.querySelectorAll(tag),
    ])
  }
  get text(): string {
    return [this.textContent, ...this.children.map((child) => child.text)].join('\n')
  }
  set innerHTML(_value: string) {
    throw new Error('Untrusted HTML must never be rendered')
  }
}

const progress = () => ({
  stationCallsign: 'BI1KBU',
  call: 'BG1ABC/P',
  kind: 'QSL',
  submittedAt: '2026-11-11T08:00:00Z',
  choices: [{ name: '纪念卡', designVersion: '2026', qsoCount: 2, eyeballCardCount: 0 }],
  state: 'WAITING_CORRECTION',
  reviewedAt: null,
  processing: false,
  correctionDeadline: '2026-11-18T08:00:00Z',
  correctionInstructions: '<img src=x onerror=attack()>请补齐地址',
  rejectionReason: null,
  cards: [
    {
      number: 1,
      designName: '纪念卡',
      designVersion: '2026',
      qsoCount: 2,
      state: 'ENDED',
      endReason: '该项不再办理',
      stage: null,
      delivery: null,
      released: false,
    },
  ],
})
const correction = () => ({
  stationCallsign: 'BI1KBU',
  call: 'BG1ABC/P',
  kind: 'QSL',
  deadline: '2026-11-18T08:00:00Z',
  instructions: '请补齐地址',
  email: 'fixed@example.test',
  delivery: {
    route: 'DIRECT',
    contact: {
      recipient: '张三',
      addressLine1: '上海市',
      addressLine2: '原地址',
      country: null,
      postalCode: null,
      phone: null,
    },
    bureauId: null,
    proposedBureau: null,
  },
})
const response = (body: unknown, status = 200) => ({
  ok: status >= 200 && status < 300,
  status,
  json: async () => body,
})
const settle = () => new Promise((resolve) => setImmediate(resolve))

function page(kind: 'progress' | 'correction', hash: string, fetch: ReturnType<typeof vi.fn>) {
  const nodes = new Map<string, Element>()
  for (const match of resource(`application-${kind}.html`).matchAll(
    /<([a-z]+)[^>]*\bid="([^"]+)"[^>]*>/g,
  )) {
    const node = new Element(match[1])
    node.hidden = /\bhidden\b/.test(match[0])
    node.disabled = /\bdisabled\b/.test(match[0])
    nodes.set(match[2], node)
  }
  const windowEvents = new Element()
  const confirm = vi.fn(() => Promise.resolve(true))
  const randomUUID = vi.fn(() => '1b8d24f2-6c30-49f5-a654-38400decb020')
  const document = {
    body: { dataset: { page: kind } },
    getElementById: (id: string) => {
      const node = nodes.get(id)
      if (!node) throw new Error(`Missing actual page element: ${id}`)
      return node
    },
    createElement: (tag: string) => new Element(tag),
  }
  runInNewContext(script, {
    document,
    fetch,
    crypto: { randomUUID },
    Intl,
    window: {
      location: { hash, search: `?token=${token}`, reload: vi.fn() },
      qslConfirm: confirm,
      addEventListener: windowEvents.addEventListener.bind(windowEvents),
    },
  })
  const element = (id: string) => document.getElementById(id)
  async function fire(id: string, event = 'click', key?: string) {
    for (const handler of element(id).listeners.get(event) || [])
      await handler({ key, preventDefault: vi.fn() })
    await settle()
  }
  return { nodes, element, fire, confirm, randomUUID }
}

it('只读页仅按fragment发POST，明确投影不展示额外私密字段或操作入口', async () => {
  const fetch = vi.fn().mockResolvedValue(
    response({
      ...progress(),
      email: 'PRIVATE_EMAIL',
      addressLine2: 'PRIVATE_ADDRESS',
      actor: 'PRIVATE_ACTOR',
      applicationId: 'PRIVATE_ID',
    }),
  )
  const view = page('progress', `#internal-application/${token}`, fetch)
  await settle()
  expect(fetch).toHaveBeenCalledTimes(1)
  const [url, input] = fetch.mock.calls[0]
  expect(url).toBe('/apis/api.qsl.halo.run/v1alpha1/application-progress/view')
  expect(input).toMatchObject({
    method: 'POST',
    credentials: 'omit',
    cache: 'no-store',
    referrerPolicy: 'no-referrer',
  })
  expect(JSON.parse(input.body)).toEqual({ applicationId: 'internal-application', token })
  expect(view.element('progress').text).toContain('BG1ABC/P')
  expect(view.element('progress').text).toContain('2026/11/18')
  expect(view.element('progress').text).toContain('<img src=x onerror=attack()>请补齐地址')
  expect(view.element('progress').text).toContain('该项不再办理')
  expect(view.element('progress').text).not.toMatch(/PRIVATE_|internal-application/)
  expect(view.element('progress').querySelectorAll('input')).toHaveLength(0)
  expect(view.element('progress').querySelectorAll('button')).toHaveLength(0)
})

it.each(['', '#bad', '#id/bad', '#%ZZ/' + token])(
  '非法fragment %s 不采用query凭据也不发请求',
  async (hash) => {
    const fetch = vi.fn()
    const view = page('progress', hash, fetch)
    await settle()
    expect(fetch).not.toHaveBeenCalled()
    expect(view.element('message').text).toContain('链接不完整或无效')
  },
)

it.each([404, 503])('只读页 %s 错误不渲染服务器附带的私密详情', async (status) => {
  const fetch = vi.fn().mockResolvedValue(response({ message: 'PRIVATE_STORAGE_PATH' }, status))
  const view = page('progress', `#application/${token}`, fetch)
  await settle()
  expect(view.element('message').text).not.toContain('PRIVATE_STORAGE_PATH')
  expect(view.element('progress').hidden).toBe(true)
  expect(view.element('reload').hidden).toBe(status === 404)
})

it('补正显示固定邮箱但不在提交中修改，按服务器返回进度显示结果', async () => {
  const fetch = vi
    .fn()
    .mockResolvedValueOnce(response(correction()))
    .mockResolvedValueOnce(
      response({
        ...progress(),
        state: 'PENDING',
        correctionDeadline: null,
        correctionInstructions: null,
      }),
    )
  const view = page('correction', `#application/round/${token}`, fetch)
  await settle()
  expect(view.element('email').text).toBe('fixed@example.test')
  view.element('address-line2').value = '补正后的地址'
  view.element('explanation').value = '已核对'
  await view.fire('correction-form', 'submit')
  const body = JSON.parse(fetch.mock.calls[1][1].body)
  expect(body.access).toEqual({ applicationId: 'application', correctionId: 'round', token })
  expect(body.content).toEqual({
    requestId: '1b8d24f2-6c30-49f5-a654-38400decb020',
    delivery: {
      route: 'DIRECT',
      contact: {
        recipient: '张三',
        addressLine1: '上海市',
        addressLine2: '补正后的地址',
        country: null,
        postalCode: null,
        phone: null,
      },
      bureauId: null,
      proposedBureau: null,
    },
    explanation: '已核对',
  })
  expect(body.content).not.toHaveProperty('email')
  expect(view.element('progress').text).toContain('待审核')
  expect(view.element('progress').text).not.toContain('fixed@example.test')
  expect(view.element('correction').hidden).toBe(true)
})

it('取消补正提交不创建提交身份或锁定表单，后续确认采用修改后的内容', async () => {
  const fetch = vi
    .fn()
    .mockResolvedValueOnce(response(correction()))
    .mockResolvedValueOnce(response({ ...progress(), state: 'PENDING' }))
  const view = page('correction', `#application/round/${token}`, fetch)
  await settle()
  view.element('address-line2').value = '尚未确认的地址'
  view.element('explanation').value = '继续核对资料'
  view.confirm.mockResolvedValueOnce(false)

  await view.fire('correction-form', 'submit')

  expect(fetch).toHaveBeenCalledTimes(1)
  expect(view.randomUUID).not.toHaveBeenCalled()
  expect(view.element('address-line2').value).toBe('尚未确认的地址')
  expect(view.element('explanation').value).toBe('继续核对资料')
  expect(view.element('fields').disabled).toBe(false)
  expect(view.element('verify-submission').hidden).toBe(true)
  await view.fire('verify-submission')
  expect(fetch).toHaveBeenCalledTimes(1)

  view.element('address-line2').value = '重新核对后的地址'
  await view.fire('correction-form', 'submit')
  expect(fetch).toHaveBeenCalledTimes(2)
  expect(view.randomUUID).toHaveBeenCalledTimes(1)
  expect(JSON.parse(fetch.mock.calls[1][1].body).content.delivery.contact.addressLine2).toBe(
    '重新核对后的地址',
  )
})

it('补正待确认时不创建命令或发请求，重复提交及核对只保存一次', async () => {
  let finishRequest: ((result: unknown) => void) | undefined
  const fetch = vi
    .fn()
    .mockResolvedValueOnce(response(correction()))
    .mockImplementationOnce(
      () =>
        new Promise((resolve) => {
          finishRequest = resolve
        }),
    )
  const view = page('correction', `#application/round/${token}`, fetch)
  await settle()
  let finishConfirmation: ((confirmed: boolean) => void) | undefined
  view.confirm.mockResolvedValue(false).mockReturnValueOnce(
    new Promise<boolean>((resolve) => {
      finishConfirmation = resolve
    }),
  )

  const first = view.fire('correction-form', 'submit')
  const repeated = view.fire('correction-form', 'submit')
  await view.fire('verify-submission')
  await settle()
  expect(fetch).toHaveBeenCalledTimes(1)
  expect(view.randomUUID).not.toHaveBeenCalled()
  expect(view.confirm).toHaveBeenCalledTimes(2)

  finishConfirmation?.(true)
  await settle()
  expect(fetch).toHaveBeenCalledTimes(2)
  expect(view.randomUUID).toHaveBeenCalledTimes(1)
  await view.fire('correction-form', 'submit')
  await view.fire('verify-submission')
  expect(fetch).toHaveBeenCalledTimes(2)

  finishRequest?.(response({ ...progress(), state: 'PENDING' }))
  await Promise.all([first, repeated])
  await settle()
  await view.fire('correction-form', 'submit')
  expect(fetch).toHaveBeenCalledTimes(2)
  expect(view.confirm).toHaveBeenCalledTimes(2)
  expect(view.element('correction').hidden).toBe(true)
})

it('未知提交锁定原命令，人工核对重用相同UUID与内容且不自动再发', async () => {
  const fetch = vi
    .fn()
    .mockResolvedValueOnce(response(correction()))
    .mockRejectedValueOnce(new Error('private connection info'))
    .mockResolvedValueOnce(response({ ...progress(), state: 'PENDING' }))
  const view = page('correction', `#application/round/${token}`, fetch)
  await settle()
  await view.fire('correction-form', 'submit')
  expect(fetch).toHaveBeenCalledTimes(2)
  expect(view.element('fields').disabled).toBe(true)
  expect(view.element('verify-submission').hidden).toBe(false)
  expect(view.element('submit-message').text).not.toContain('private connection info')
  view.element('address-line2').value = '外部篡改不能替换原命令'
  await view.fire('verify-submission')
  expect(fetch).toHaveBeenCalledTimes(3)
  expect(fetch.mock.calls[2][1].body).toBe(fetch.mock.calls[1][1].body)
  expect(view.randomUUID).toHaveBeenCalledTimes(1)
  expect(view.confirm).toHaveBeenCalledTimes(1)
})

it('确定无效输入保留表单可修改，新局四项与局邮箱进入delivery', async () => {
  const fetch = vi
    .fn()
    .mockResolvedValueOnce(response(correction()))
    .mockResolvedValueOnce(response({ message: '请核对新卡片局资料' }, 400))
  const view = page('correction', `#application/round/${token}`, fetch)
  await settle()
  view.element('route').value = 'PROPOSED_BUREAU'
  await view.fire('route', 'change')
  for (const [id, value] of Object.entries({
    name: '新卡片局',
    country: '中国',
    recipient: '收件名称',
    'address-line1': '北京市',
    'address-line2': '公开中转地址',
    email: 'bureau@example.test',
  }))
    view.element(`proposal-${id}`).value = value
  await view.fire('correction-form', 'submit')
  const content = JSON.parse(fetch.mock.calls[1][1].body).content
  expect(content.delivery).toMatchObject({
    route: 'PROPOSED_BUREAU',
    contact: null,
    bureauId: null,
    proposedBureau: {
      name: '新卡片局',
      country: '中国',
      recipient: '收件名称',
      addressLine1: '北京市',
      addressLine2: '公开中转地址',
      email: 'bureau@example.test',
    },
  })
  expect(content).not.toHaveProperty('email')
  expect(view.element('proposal-fields').disabled).toBe(false)
  expect(view.element('direct-fields').disabled).toBe(true)
  expect(view.element('fields').disabled).toBe(false)
  expect(view.element('proposal-name').value).toBe('新卡片局')
  expect(view.element('submit-message').text).toContain('请核对新卡片局资料')
})

it('正式局目录只用本轮凭据POST且分页，选择ID不显示在文本中', async () => {
  const data = {
    ...correction(),
    delivery: {
      route: 'BUREAU',
      contact: null,
      bureauId: 'ORIGINAL_BUREAU_ID',
      proposedBureau: null,
    },
  }
  const fetch = vi
    .fn()
    .mockResolvedValueOnce(response(data))
    .mockResolvedValueOnce(
      response({
        items: [
          {
            id: 'NEW_BUREAU_ID',
            name: '正式卡片局',
            country: null,
            recipient: '公开收件名',
            addressLine2: '公开地址',
            postalCode: '100000',
          },
        ],
        page: 1,
        size: 20,
        total: 25,
      }),
    )
    .mockResolvedValueOnce(response({ items: [], page: 2, size: 20, total: 25 }))
    .mockResolvedValueOnce(response({ ...progress(), state: 'PENDING' }))
  const view = page('correction', `#application/round/${token}`, fetch)
  await settle()
  expect(view.element('bureau-current').text).not.toContain('ORIGINAL_BUREAU_ID')
  view.element('bureau-query').value = ' 中国 '
  await view.fire('bureau-search')
  expect(fetch.mock.calls[1][0]).toBe(
    '/apis/api.qsl.halo.run/v1alpha1/application-correction/bureaus',
  )
  expect(JSON.parse(fetch.mock.calls[1][1].body)).toEqual({
    access: { applicationId: 'application', correctionId: 'round', token },
    page: 1,
    size: 20,
    query: '中国',
  })
  expect(view.element('bureau-options').text).toContain('公开收件名')
  expect(view.element('bureau-options').text).not.toContain(' · null')
  expect(view.element('bureau-options').text).not.toContain('NEW_BUREAU_ID')
  const radio = view.element('bureau-options').querySelectorAll('input')[0]
  for (const handler of radio.listeners.get('change') || [])
    await handler({ preventDefault: vi.fn() })
  view.confirm.mockResolvedValueOnce(false)
  await view.fire('reload')
  expect(fetch).toHaveBeenCalledTimes(2)
  expect(view.element('bureau-current').text).toContain('正式卡片局')
  await view.fire('bureau-next')
  expect(JSON.parse(fetch.mock.calls[2][1].body).page).toBe(2)
  await view.fire('correction-form', 'submit')
  expect(JSON.parse(fetch.mock.calls[3][1].body).content.delivery).toEqual({
    route: 'BUREAU',
    contact: null,
    bureauId: 'NEW_BUREAU_ID',
    proposedBureau: null,
  })
})

it('重新读取需确认放弃已改表单，取消时保留全部输入与路线且不发请求', async () => {
  const fetch = vi.fn().mockResolvedValue(response(correction()))
  const view = page('correction', `#application/round/${token}`, fetch)
  await settle()
  for (const [id, value] of Object.entries({
    recipient: '补正收件人',
    country: '中国',
    'address-line2': '尚未保存的地址',
    'postal-code': '100000',
    phone: '123456',
    'proposal-name': '候选局',
    'proposal-country': '中国',
    'proposal-recipient': '候选局收件人',
    'proposal-address-line2': '公开地址',
    'proposal-postal-code': '200000',
    'proposal-phone': '654321',
    'proposal-email': 'bureau@example.test',
    'proposal-instructions': '周末接收',
    explanation: '补正说明',
    route: 'PROPOSED_BUREAU',
  }))
    view.element(id).value = value
  await view.fire('route', 'change')
  const values = Array.from(view.nodes, ([id, node]) => [id, node.value])
  view.confirm.mockResolvedValue(false)
  await view.fire('reload')
  expect(fetch).toHaveBeenCalledTimes(1)
  expect(Array.from(view.nodes, ([id, node]) => [id, node.value])).toEqual(values)
  expect(view.element('fields').disabled).toBe(false)
  expect(view.element('proposal-fields').disabled).toBe(false)
})

it('补正重读等待确认时不发请求，重复点击确认后只读取一次', async () => {
  const fetch = vi.fn().mockResolvedValue(response(correction()))
  const view = page('correction', `#application/round/${token}`, fetch)
  await settle()
  view.element('address-line2').value = '等待确认的地址'
  let finish: ((confirmed: boolean) => void) | undefined
  view.confirm.mockResolvedValue(false).mockReturnValueOnce(
    new Promise<boolean>((resolve) => {
      finish = resolve
    }),
  )
  const first = view.fire('reload')
  const repeated = view.fire('reload')
  await settle()
  expect(view.confirm).toHaveBeenCalledTimes(2)
  expect(fetch).toHaveBeenCalledTimes(1)
  expect(view.element('address-line2').value).toBe('等待确认的地址')

  finish?.(true)
  await Promise.all([first, repeated])
  expect(fetch).toHaveBeenCalledTimes(2)
  expect(view.element('address-line2').value).toBe('原地址')
})
