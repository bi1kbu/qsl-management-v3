import { readFileSync } from 'node:fs'
import { runInNewContext } from 'node:vm'
import { expect, it, vi } from 'vitest'

const resource = (name: string) =>
  readFileSync(new URL(`../../src/main/resources/${name}`, import.meta.url), 'utf8')
const base = '/apis/api.qsl.halo.run/v1alpha1/receipt'
const groupId = 'e14de089-e6af-40ed-92ba-64a36e81e6cf'
const entry = { callsignId: 'resolved-instance', callsign: 'BI1AAA' }
const receipt = (confirmedAt: string | null = null) => ({
  senderCallsign: 'BI1AAA',
  recipientCallsign: 'BG1BBB',
  cards: [
    { cardId: 'CARD-001', type: 'QSL', qsos: [{ qsoDate: '2026-12-01', mode: 'CW', band: '20m' }] },
  ],
  confirmedAt,
  hasSubsequentShipment: false,
})
const response = (body: unknown, status = 200) => ({
  ok: status >= 200 && status < 300,
  status,
  json: async () => body,
})
const settle = () => new Promise((resolve) => setImmediate(resolve))

type Event = { preventDefault: () => void }
class Element {
  hidden = false
  disabled = false
  value = ''
  textContent = ''
  className = ''
  valid = true
  children: Element[] = []
  listeners = new Map<string, ((event: Event) => unknown)[]>()
  focus = vi.fn()
  scrollIntoView = vi.fn()
  classList = { add: vi.fn() }
  addEventListener(name: string, handler: (event: Event) => unknown) {
    this.listeners.set(name, [...(this.listeners.get(name) || []), handler])
  }
  append(...children: Element[]) {
    this.children.push(...children)
  }
  replaceChildren(...children: Element[]) {
    this.children = children
  }
  reportValidity() {
    return this.valid
  }
  getBoundingClientRect() {
    return { height: 480 }
  }
  get text(): string {
    return [this.textContent, ...this.children.map((child) => child.text)].join('\n')
  }
  set innerHTML(_value: string) {
    throw new Error('Receipt must not render untrusted markup')
  }
}

function page(fetch: ReturnType<typeof vi.fn>, search = '', hash = '') {
  const nodes = new Map<string, Element>()
  for (const match of resource('receipt.html').matchAll(/<[^>]+\bid="([^"]+)"[^>]*>/g)) {
    const node = new Element()
    node.hidden = /\bhidden\b/.test(match[0])
    nodes.set(match[1], node)
  }
  const get = (id: string) => {
    const node = nodes.get(id)
    if (!node) throw new Error(`Missing actual receipt element: ${id}`)
    return node
  }
  const location = { search, hash, origin: 'https://station.example', reload: vi.fn() }
  const storage = { getItem: vi.fn(), setItem: vi.fn() }
  const logs = { log: vi.fn(), warn: vi.fn(), error: vi.fn() }
  const postMessage = vi.fn()
  runInNewContext(resource('static/receipt.js'), {
    URLSearchParams,
    fetch,
    localStorage: storage,
    console: logs,
    document: {
      body: new Element(),
      getElementById: get,
      createElement: () => new Element(),
      querySelector: () => new Element(),
    },
    window: { location, parent: { postMessage }, addEventListener() {} },
  })
  async function fire(id: string, event = 'click') {
    for (const handler of get(id).listeners.get(event) || [])
      await handler({ preventDefault: vi.fn() })
    await settle()
  }
  async function fill(call = 'BG1BBB', group = groupId) {
    get('recipient-input').value = call
    await fire('recipient-input', 'input')
    get('group-input').value = group
    await fire('group-input', 'input')
  }
  return { get, fire, fill, location, storage, logs, postMessage }
}

it.each([
  ['', {}],
  ['?callsignId=chosen-instance', { callsignId: 'chosen-instance' }],
  ['?callsignId=', { callsignId: '' }],
])('入口 %s 先解析发卡实例，后续始终使用服务端返回的实例', async (search, payload) => {
  const fetch = vi
    .fn()
    .mockResolvedValueOnce(response(entry))
    .mockResolvedValueOnce(response(receipt()))
  const view = page(fetch, search)
  await settle()
  expect(fetch).toHaveBeenCalledTimes(1)
  expect(fetch.mock.calls[0]).toEqual([
    `${base}/entry`,
    expect.objectContaining({ method: 'POST', body: JSON.stringify(payload) }),
  ])
  expect(view.get('entry-sender').text).toBe('BI1AAA')
  expect(view.get('entry').hidden).toBe(false)
  expect(view.get('content').hidden).toBe(true)
  await view.fill(' bg1bbb/P ', ` ${groupId.toUpperCase()} `)
  await view.fire('lookup-form', 'submit')
  expect(JSON.parse(fetch.mock.calls[1][1].body)).toEqual({
    callsignId: 'resolved-instance',
    recipientCallsign: ' bg1bbb/P ',
    groupId: ` ${groupId.toUpperCase()} `,
  })
  expect(fetch.mock.calls[1][0]).toBe(`${base}/lookup`)
  expect(view.get('cards').text).toContain('2026-12-01')
  expect(view.get('recipient').text).toBe('BG1BBB')
})

it('显式实例不可用时不退回默认；重试继续解析同一实例', async () => {
  const fetch = vi
    .fn()
    .mockResolvedValueOnce(response({ message: 'PRIVATE_DETAILS' }, 404))
    .mockResolvedValueOnce(response(entry))
  const view = page(fetch, '?callsignId=missing-instance')
  await settle()
  expect(view.get('entry').hidden).toBe(true)
  expect(view.get('message').text).toContain('没有可用的发卡呼号')
  expect(view.get('message').text).not.toContain('PRIVATE_DETAILS')
  expect(view.get('retry').hidden).toBe(false)
  await view.fire('retry')
  expect(fetch.mock.calls.map(([url, input]) => [url, JSON.parse(input.body)])).toEqual([
    [`${base}/entry`, { callsignId: 'missing-instance' }],
    [`${base}/entry`, { callsignId: 'missing-instance' }],
  ])
  expect(view.get('entry').hidden).toBe(false)
})

it('输入不完整时保留浏览器表单校验，不读取或确认卡片', async () => {
  const fetch = vi.fn().mockResolvedValue(response(entry))
  const view = page(fetch)
  await settle()
  view.get('lookup-form').valid = false
  await view.fire('lookup-form', 'submit')
  await view.fire('confirm')
  await view.fire('submit')
  expect(fetch).toHaveBeenCalledTimes(1)
  expect(view.get('confirmation').hidden).toBe(true)
})

it.each([
  [400, '核对收件方呼号和虚拟包裹编号'],
  [404, '未找到可确认的卡片'],
  [429, '操作较频繁'],
  [503, '重新读取后核对结果'],
])('编号查询 %s 失败清空原结果，并允许按相同条件重试', async (status, message) => {
  const fetch = vi
    .fn()
    .mockResolvedValueOnce(response(entry))
    .mockResolvedValueOnce(response(receipt()))
    .mockResolvedValueOnce(response({ message: 'PRIVATE_ERROR' }, Number(status)))
    .mockResolvedValueOnce(response(receipt()))
  const view = page(fetch)
  await settle()
  await view.fill()
  await view.fire('lookup-form', 'submit')
  expect(view.get('content').hidden).toBe(false)
  await view.fire('lookup-form', 'submit')
  expect(view.get('content').hidden).toBe(true)
  expect(view.get('cards').children).toHaveLength(0)
  expect(view.get('message').text).toContain(String(message))
  expect(view.get('message').text).not.toContain('PRIVATE_ERROR')
  await view.fire('confirm')
  await view.fire('submit')
  expect(fetch).toHaveBeenCalledTimes(3)
  await view.fire('retry')
  expect(fetch.mock.calls[3]).toEqual(fetch.mock.calls[1])
  expect(view.get('content').hidden).toBe(false)
})

it.each(['recipient-input', 'group-input'])('修改 %s 立即清除旧确认对象和卡片', async (id) => {
  const fetch = vi
    .fn()
    .mockResolvedValueOnce(response(entry))
    .mockResolvedValueOnce(response(receipt()))
  const view = page(fetch)
  await settle()
  await view.fill()
  await view.fire('lookup-form', 'submit')
  await view.fire('confirm')
  expect(view.get('confirmation').hidden).toBe(false)
  view.get(id).value = 'changed'
  await view.fire(id, 'input')
  expect(view.get('content').hidden).toBe(true)
  expect(view.get('cards').children).toHaveLength(0)
  expect(view.get('confirmation').hidden).toBe(true)
  await view.fire('submit')
  expect(fetch).toHaveBeenCalledTimes(2)
})

it('等待查询时禁用表单；输入发生变化后，迟到结果不会回填旧卡片', async () => {
  let resolveLookup!: (value: ReturnType<typeof response>) => void
  const pending = new Promise<ReturnType<typeof response>>((resolve) => {
    resolveLookup = resolve
  })
  const fetch = vi.fn().mockResolvedValueOnce(response(entry)).mockReturnValueOnce(pending)
  const view = page(fetch)
  await settle()
  await view.fill()
  await view.fire('lookup-form', 'submit')
  expect(view.get('lookup').disabled).toBe(true)
  expect(view.get('recipient-input').disabled).toBe(true)
  expect(view.get('message').text).toContain('正在读取本次卡片')
  // A programmatic/autofill input event must invalidate an already submitted lookup as well.
  view.get('group-input').value = 'changed'
  await view.fire('group-input', 'input')
  resolveLookup(response(receipt()))
  await settle()
  expect(view.get('content').hidden).toBe(true)
  expect(view.get('cards').children).toHaveLength(0)
  expect(view.get('lookup').disabled).toBe(false)
})

it('编号签收在列表旁二次确认，取消不写入；成功后不再提供确认动作', async () => {
  const fetch = vi
    .fn()
    .mockResolvedValueOnce(response(entry))
    .mockResolvedValueOnce(response(receipt()))
    .mockResolvedValueOnce(response(receipt('2026-12-07T10:00:00Z')))
  const search = '?embed=1&eid=receipt-one&callsignId=chosen&token=ignored'
  const view = page(fetch, search)
  await settle()
  await view.fill()
  await view.fire('lookup-form', 'submit')
  await view.fire('confirm')
  expect(view.get('confirmation-summary').text).toContain('来自 BI1AAA，寄给 BG1BBB，共 1 张')
  expect(view.get('confirmation').scrollIntoView).toHaveBeenCalledWith({ block: 'nearest' })
  expect(view.get('submit').focus).toHaveBeenCalled()
  await view.fire('cancel')
  expect(view.get('confirmation').hidden).toBe(true)
  expect(view.get('confirm').focus).toHaveBeenCalled()
  expect(fetch).toHaveBeenCalledTimes(2)
  await view.fire('confirm')
  await view.fire('submit')
  expect(fetch.mock.calls[2]).toEqual([
    `${base}/confirm-by-number`,
    expect.objectContaining({
      credentials: 'omit',
      cache: 'no-store',
      referrerPolicy: 'no-referrer',
      body: JSON.stringify({
        callsignId: entry.callsignId,
        recipientCallsign: 'BG1BBB',
        groupId,
        acknowledgement: 'ALL_RECEIVED',
      }),
    }),
  ])
  expect(view.get('result').text).toContain('已确认收到')
  expect(view.get('action').hidden).toBe(true)
  expect(view.get('confirmation').hidden).toBe(true)
  await view.fire('confirm')
  await view.fire('submit')
  expect(fetch).toHaveBeenCalledTimes(3)
  expect(view.location.search).toBe(search)
  expect(view.location.hash).toBe('')
  expect(view.storage.setItem).not.toHaveBeenCalled()
  expect(view.logs.log).not.toHaveBeenCalled()
  expect(view.logs.warn).not.toHaveBeenCalled()
  expect(view.logs.error).not.toHaveBeenCalled()
  expect(view.postMessage).toHaveBeenCalledExactlyOnceWith(
    { type: 'qsl-card-height', embedId: 'receipt-one', height: 480 },
    'https://station.example',
  )
})

it('确认请求失败后只允许重新读取，已完成的服务端结果按幂等已确认状态显示', async () => {
  const fetch = vi
    .fn()
    .mockResolvedValueOnce(response(entry))
    .mockResolvedValueOnce(response(receipt()))
    .mockRejectedValueOnce(new Error('PRIVATE_NETWORK_DETAIL'))
    .mockResolvedValueOnce(response(receipt('2026-12-07T10:00:00Z')))
  const view = page(fetch)
  await settle()
  await view.fill()
  await view.fire('lookup-form', 'submit')
  await view.fire('confirm')
  await view.fire('submit')
  expect(view.get('content').hidden).toBe(true)
  expect(view.get('cards').children).toHaveLength(0)
  expect(view.get('message').text).toContain('重新读取后核对结果')
  expect(view.get('message').text).not.toContain('PRIVATE_NETWORK_DETAIL')
  await view.fire('retry')
  expect(fetch.mock.calls[3][0]).toBe(`${base}/lookup`)
  expect(view.get('result').text).toContain('已确认收到')
  expect(view.get('action').hidden).toBe(true)
})

it('已发布完整片段继续直达，并沿用原确认接口而不解析默认实例', async () => {
  const token = 't'.repeat(43)
  const fetch = vi
    .fn()
    .mockResolvedValueOnce(response(receipt()))
    .mockResolvedValueOnce(response(receipt('2026-12-07T10:00:00Z')))
  const view = page(fetch, '?callsignId=ignored&cardId=OLD-1', `#parcel-1/group-1/${token}`)
  await settle()
  expect(view.get('entry').hidden).toBe(true)
  expect(fetch.mock.calls[0][0]).toBe(`${base}/view`)
  await view.fire('confirm')
  await view.fire('submit')
  expect(fetch.mock.calls[1][0]).toBe(`${base}/confirm`)
  expect(JSON.parse(fetch.mock.calls[1][1].body)).toEqual({
    parcelId: 'parcel-1',
    groupId: 'group-1',
    token,
    acknowledgement: 'ALL_RECEIVED',
  })
  expect(view.get('result').text).toContain('已确认收到')
})
