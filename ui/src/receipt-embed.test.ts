import { readFileSync } from 'node:fs'
import { runInNewContext } from 'node:vm'
import { expect, it, vi } from 'vitest'

const resource = (name: string) =>
  readFileSync(new URL(`../../src/main/resources/${name}`, import.meta.url), 'utf8')

interface ReceiptNode {
  hidden: boolean
  textContent: string
  value: string
  disabled: boolean
  className: string
  classList: { add: ReturnType<typeof vi.fn> }
  children: ReceiptNode[]
  handlers: Map<string, (event?: unknown) => unknown>
  addEventListener(name: string, handler: (event?: unknown) => unknown): void
  append(...children: ReceiptNode[]): void
  replaceChildren(): void
  showModal: ReturnType<typeof vi.fn>
  close: ReturnType<typeof vi.fn>
  getBoundingClientRect(): { height: number }
}

function receipt(search = '', cards: unknown[] = []) {
  function node(hidden = false): ReceiptNode {
    return {
      hidden,
      textContent: '',
      value: '',
      disabled: false,
      className: '',
      classList: { add: vi.fn() },
      children: [] as ReceiptNode[],
      handlers: new Map<string, (event?: unknown) => unknown>(),
      addEventListener(name: string, handler: (event?: unknown) => unknown) {
        this.handlers.set(name, handler)
      },
      append(...children: ReceiptNode[]) {
        this.children.push(...children)
      },
      replaceChildren() {
        this.children = []
      },
      showModal: vi.fn(),
      close: vi.fn(),
      getBoundingClientRect: () => ({ height: 420 }),
    }
  }
  const nodes = new Map(
    Array.from(resource('receipt.html').matchAll(/<[^>]+ id="([^"]+)"[^>]*>/g), ([tag, id]) => [
      id,
      node(/\bhidden\b/.test(tag)),
    ]),
  )
  const postMessage = vi.fn()
  const fetch = vi.fn(async () => ({
    ok: true,
    status: 200,
    json: async () => ({ senderCallsign: 'BI1AAA', recipientCallsign: 'BG1BBB', cards }),
  }))
  const body = node()
  const main = node()
  runInNewContext(resource('static/receipt.js'), {
    URL,
    URLSearchParams,
    fetch,
    document: {
      body,
      getElementById: (id: string) => nodes.get(id),
      createElement: () => node(),
      querySelector: () => main,
    },
    window: {
      parent: { postMessage },
      location: {
        hash: `#parcel-1/group-1/${'t'.repeat(43)}`,
        search,
        origin: 'https://station.example',
      },
      addEventListener() {},
    },
  })
  return { nodes, body, postMessage, fetch }
}

it('同站签收嵌入只发送高度消息，不向文章发送专属凭据', async () => {
  const page = receipt('?embed=1&eid=receipt-one')
  await vi.waitFor(() => expect(page.nodes.get('content')?.hidden).toBe(false))
  expect(page.body.classList.add).toHaveBeenCalledWith('receipt-embed')
  expect(page.postMessage).toHaveBeenCalledExactlyOnceWith(
    { type: 'qsl-card-height', embedId: 'receipt-one', height: 420 },
    'https://station.example',
  )
  expect(page.fetch).toHaveBeenCalledTimes(1)
})

it('普通签收页不启用文章嵌入消息', async () => {
  const page = receipt()
  await vi.waitFor(() => expect(page.nodes.get('content')?.hidden).toBe(false))
  expect(page.postMessage).not.toHaveBeenCalled()
  expect(page.body.classList.add).not.toHaveBeenCalled()
})

it('邮寄的线下眼球卡显示自身交换资料，不误显示成QSL通联表', async () => {
  const page = receipt('?embed=1', [
    {
      cardId: 'card-offline',
      type: 'EYEBALL_OFFLINE',
      exchangeDate: '2026-12-01',
      exchangeTime: '10:00',
    },
  ])
  await vi.waitFor(() => expect(page.nodes.get('content')?.hidden).toBe(false))
  const lines = page.nodes.get('cards')?.children[0].children.map((item) => item.textContent)
  expect(lines).toEqual(['card-offline', '线下眼球卡', '交换时间（UTC）：2026-12-01 10:00'])
  expect(page.nodes.get('action')?.hidden).toBe(false)
})
