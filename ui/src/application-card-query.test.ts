import { readFileSync } from 'node:fs'
import { runInNewContext } from 'node:vm'
import { expect, it, vi } from 'vitest'

const resource = (name: string) =>
  readFileSync(new URL(`../../src/main/resources/${name}`, import.meta.url), 'utf8')
const script = resource('static/application-card-query.js')
const html = resource('application-card-query.html')
const settle = () => new Promise((resolve) => setImmediate(resolve))

class Element {
  children: Element[] = []
  textContent = ''
  height = 300
  hidden = false
  disabled = false
  value: number | string = ''
  maxLength = 0
  classes = new Set<string>()
  classList = {
    add: (name: string) => this.classes.add(name),
    toggle: (name: string, force: boolean) =>
      force ? this.classes.add(name) : this.classes.delete(name),
  }
  listeners = new Map<string, () => unknown>()
  attributes = new Map<string, string>()
  append(node: Element) {
    this.children.push(node)
  }
  replaceChildren(...nodes: Element[]) {
    this.children = nodes
  }
  addEventListener(event: string, callback: (event: { preventDefault: () => void }) => unknown) {
    this.listeners.set(event, () => callback({ preventDefault: () => undefined }))
  }
  trigger(event: string) {
    return this.listeners.get(event)?.()
  }
  getBoundingClientRect() {
    return { height: this.height }
  }
  setAttribute(name: string, value: string) {
    this.attributes.set(name, value)
  }
  get text(): string {
    return [this.textContent, ...this.children.map((node) => node.text)].join(' ')
  }
  set innerHTML(_value: string) {
    throw new Error('Query values must be rendered as text')
  }
}

const entry = {
  callsignId: 'resolved-scope',
  call: 'BI1KBU',
  summary: {
    cardTotal: 17,
    qsoTotal: 39,
    eyeballTotal: 5,
    sentTotal: 8,
    pendingSendTotal: 3,
    deliverySignedTotal: 1,
    receivedTotal: 20,
  },
}
const qso = {
  id: 'internal-qso-id',
  fields: {
    stationCallsign: 'BI1KBU',
    call: 'BG1ABC/P',
    qsoDate: '2026-12-01',
    timeOn: null,
    freq: '14.250',
    band: '20m',
    mode: 'SSB',
    qth: '<img src=x onerror=alert()>',
  },
}
const card = {
  id: 'C0017',
  type: 'EYEBALL_OFFLINE',
  createdDate: '2026-12-02',
  sent: false,
  received: true,
  receiptConfirmed: null,
  delivery: 'HANDED_OVER',
}
const response = (data: unknown, status = 200) => ({
  ok: status >= 200 && status < 300,
  status,
  json: async () => data,
})

type Input = { callsignId?: string; call: string; size: number; qsoPage: number; cardPage: number }
type Handler = (action: string, input: Input) => unknown | Promise<unknown>

function setup(search = '', handler?: Handler, embedded = false) {
  const nodes = new Map<string, Element>()
  for (const match of html.matchAll(/<[a-z]+[^>]*\bid="([^"]+)"[^>]*>/g)) {
    const node = new Element()
    node.hidden = /\bhidden\b/.test(match[0])
    node.maxLength = Number(/maxlength="(\d+)"/.exec(match[0])?.[1])
    nodes.set(match[1], node)
  }
  const el = (id: string) => {
    const node = nodes.get(id)
    if (!node) throw new Error(`Missing real HTML element ${id}`)
    return node
  }
  const fetch = vi.fn(async (url: string, options: { body: string }) => {
    const action = url.replace('/apis/api.qsl.halo.run/v1alpha1/public-card-query/', '')
    const input = JSON.parse(options.body) as Input
    const result = await handler?.(action, input)
    if (result !== undefined) return result
    if (action === 'entry') return response(entry)
    if (action !== 'records') throw new Error(`Unexpected route ${url}`)
    return response({
      call: input.call === 'bg1def' ? 'BG1DEF' : 'BG1ABC',
      qsos: { items: [qso], page: input.qsoPage, size: input.size, total: 39 },
      cards: { items: [card], page: input.cardPage, size: input.size, total: 22 },
    })
  })
  const body = new Element()
  const postMessage = vi.fn()
  let resize: (() => void) | undefined
  class ResizeObserver {
    constructor(callback: () => void) {
      resize = callback
    }
    observe(target: Element) {
      expect(target).toBe(el('query-page'))
    }
  }
  const window = {
    location: { search, origin: 'http://localhost:8091' },
    parent: { postMessage },
    ResizeObserver,
    addEventListener: vi.fn(),
  }
  if (!embedded) Object.assign(window, { parent: window })
  runInNewContext(script, {
    document: { body, getElementById: el, createElement: () => new Element() },
    window,
    URLSearchParams,
    fetch,
  })
  function submit(call: string) {
    el('search-call').value = call
    el('search-form').trigger('submit')
  }
  return { el, fetch, submit, body, postMessage, resize: () => resize?.() }
}

it('loads default-scope statistics without a records request before entering a callsign', async () => {
  const page = setup()
  await settle()
  expect(page.fetch).toHaveBeenCalledTimes(1)
  expect(page.fetch.mock.calls[0][1]).toMatchObject({
    credentials: 'omit',
    cache: 'no-store',
    body: '{"callsignId":null}',
  })
  expect(page.el('query-station').text).toContain('BI1KBU')
  for (const [key, value] of Object.entries(entry.summary)) {
    expect(page.el(key).textContent).toBe(String(value))
  }
  expect(page.el('qso-empty').text).toContain('请输入呼号')
})

it('submits the prefill to the explicit entry and displays the subject returned by the server', async () => {
  const page = setup('?callsignId=scope-a&cs=%20bg1abc%2Fp%20')
  await settle()
  expect(page.fetch.mock.calls.map(([, options]) => JSON.parse(options.body))).toEqual([
    { callsignId: 'scope-a' },
    { callsignId: 'resolved-scope', call: 'bg1abc/p', qsoPage: 1, cardPage: 1, size: 20 },
  ])
  expect(page.el('search-call').value).toBe('BG1ABC')
  expect(page.el('search-status').text).toBe('BG1ABC 有 39 条通联记录、22 张卡片。')
  expect(page.el('qso-rows').children[0].children.map((cell) => cell.textContent)).toEqual([
    '1\nBI1KBU → BG1ABC/P',
    '2026-12-01',
    '—',
    '14.250 / 20m / SSB',
    '<img src=x onerror=alert()>',
  ])
  expect(page.el('card-rows').children[0].children.map((cell) => cell.textContent)).toEqual([
    'C0017',
    '线下眼球卡',
    '否',
    '是',
    '未知',
    '2026-12-02',
    '已面交',
  ])
})

it('paginates each table independently and restarts both pages on a new search', async () => {
  const page = setup('?callSign=bg1abc%2Fp')
  await settle()
  page.el('search-call').value = 'bg1def'
  page.el('qso-next').trigger('click')
  await settle()
  expect(page.el('qso-rows').children[0].children[0].text).toContain('21')
  expect(page.el('qso-next').disabled).toBe(true)
  expect(page.el('card-page').text).toBe('第 1 / 2 页')
  page.el('card-next').trigger('click')
  await settle()
  expect(page.el('qso-page').text).toBe('第 2 / 2 页')
  const lastInput = () => JSON.parse(page.fetch.mock.calls.at(-1)![1].body)
  expect(lastInput()).toMatchObject({ call: 'BG1ABC', qsoPage: 2, cardPage: 2 })
  expect(page.el('search-call').value).toBe('bg1def')
  page.submit(' bg1def ')
  await settle()
  expect(lastInput()).toMatchObject({ call: 'bg1def', qsoPage: 1, cardPage: 1 })
  expect(page.el('search-call').value).toBe('BG1DEF')
})

it('returns to an available page when records shrink between page requests', async () => {
  let shrank = false
  const page = setup('?cs=BG1ABC/P', (action, input) => {
    if (action !== 'records') return
    if (input.qsoPage === 4) shrank = true
    return response({
      call: 'BG1ABC',
      qsos: {
        items: shrank && input.qsoPage > 1 ? [] : [qso],
        page: input.qsoPage,
        size: input.size,
        total: shrank ? 8 : 79,
      },
      cards: { items: [card], page: input.cardPage, size: input.size, total: 22 },
    })
  })
  await settle()
  page.el('card-next').trigger('click')
  await settle()
  for (let current = 1; current < 4; current++) {
    page.el('qso-next').trigger('click')
    await settle()
  }

  expect(page.el('qso-empty').text).toContain('当前页已无记录')
  expect(page.el('qso-pages').hidden).toBe(false)
  expect(page.el('qso-page').text).toBe('共 1 页')
  expect(page.el('qso-previous').disabled).toBe(false)
  expect(page.el('qso-next').disabled).toBe(true)
  page.el('qso-previous').trigger('click')
  await settle()
  expect(JSON.parse(page.fetch.mock.calls.at(-1)![1].body)).toMatchObject({
    qsoPage: 1,
    cardPage: 2,
  })
  expect(page.el('qso-table').hidden).toBe(false)
  expect(page.el('qso-pages').hidden).toBe(true)
})

it.each([undefined, ' ', 123])(
  'rejects result pages with an invalid returned call (%s)',
  async (call) => {
    const page = setup('?cs=BG1ABC/P', (action, input) => {
      if (action !== 'records' || input.call !== 'BG2DEF/P') return
      return response({
        call,
        qsos: { items: [qso], page: 1, size: 20, total: 1 },
        cards: { items: [card], page: 1, size: 20, total: 1 },
      })
    })
    await settle()
    expect(page.el('card-table').hidden).toBe(false)
    page.submit('BG2DEF/P')
    await settle()
    expect(page.el('search-call').value).toBe('BG2DEF/P')
    expect(page.el('search-status').text).toBe('查询失败，请稍后重试。')
    expect(page.el('qso-rows').children).toEqual([])
    expect(page.el('card-rows').children).toEqual([])
  },
)

it('clears previous rows on failure and discards an earlier response from a different callsign', async () => {
  let finishOld: ((value: unknown) => void) | undefined
  const page = setup('?cs=BG1ABC/P', (action, input) => {
    if (action !== 'records') return
    if (input.call === 'BG2OLD')
      return new Promise((resolve) => {
        finishOld = resolve
      })
    if (input.call === 'BG3NEW') return response({ message: '稍后再试' }, 429)
  })
  await settle()
  expect(page.el('card-table').hidden).toBe(false)
  page.submit('BG2OLD')
  expect(page.el('card-rows').children).toEqual([])
  page.submit('BG3NEW')
  await settle()
  finishOld?.(response({ qsos: { items: [qso], page: 1, size: 20, total: 1 } }))
  await settle()
  expect(page.el('search-status').text).toBe('稍后再试')
  expect(page.el('card-table').hidden).toBe(true)
  expect(page.el('qso-table').hidden).toBe(true)
  expect(page.el('query-results').attributes.get('aria-busy')).toBe('false')
})

it('distinguishes a closed guest entry, a failed data read, and valid empty results', async () => {
  const closed = setup('?callsignId=closed&callSign=BG1ABC', (action) =>
    action === 'entry' ? response({ message: 'not found' }, 404) : undefined,
  )
  const failed = setup('', (action) => (action === 'entry' ? response({}, 503) : undefined))
  const empty = setup('?cs=BG1ABC', (action) => {
    const page = { items: [], page: 1, size: 20, total: 0 }
    if (action === 'records') return response({ call: 'BG1ABC', qsos: page, cards: page })
  })
  await settle()
  expect(closed.el('entry-status').text).toContain('暂未开放')
  expect(closed.el('query-content').hidden).toBe(true)
  expect(closed.fetch).toHaveBeenCalledTimes(1)
  expect(failed.el('entry-status').text).toContain('暂时无法读取')
  expect(failed.el('entry-retry').hidden).toBe(false)
  expect(empty.el('qso-empty').text).toContain('未查询到通联记录')
  expect(empty.el('card-empty').text).toContain('未查询到卡片记录')
})

it('clears visible data when the instance closes between entry and another records request', async () => {
  const page = setup('?cs=BG1ABC/P', (action, input) => {
    if (action === 'records' && input.call === 'BG4ABC') return response({}, 404)
  })
  await settle()
  expect(page.el('card-rows').children).toHaveLength(1)
  page.submit('BG4ABC')
  await settle()
  expect(page.el('entry-status').text).toContain('暂未开放')
  expect(page.el('query-content').hidden).toBe(true)
  expect(page.el('cardTotal').textContent).toBe('')
  expect(page.el('card-rows').children).toEqual([])
})

it('resizes a same-origin embed in both directions and sends only the height and embed identity', async () => {
  const page = setup('?embed=yes&embedId=qsl-card-test&callSign=BG1ABC', undefined, true)
  await settle()
  expect(page.body.classes.has('query-embed')).toBe(true)
  page.el('query-page').height = 900.5
  page.resize()
  page.el('query-page').height = 341
  page.resize()
  page.resize()
  expect(page.postMessage.mock.calls).toEqual([
    [{ type: 'qsl-card-height', embedId: 'qsl-card-test', height: 901 }, 'http://localhost:8091'],
    [{ type: 'qsl-card-height', embedId: 'qsl-card-test', height: 341 }, 'http://localhost:8091'],
  ])
})
