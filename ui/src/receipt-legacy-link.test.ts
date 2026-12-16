import { readFileSync } from 'node:fs'
import { runInNewContext } from 'node:vm'
import { expect, it, vi } from 'vitest'

const resource = (name: string) =>
  readFileSync(new URL(`../../src/main/resources/${name}`, import.meta.url), 'utf8')

function loadReceipt(search: string, hash: string, status = 200) {
  const html = resource('receipt.html')
  const nodes = new Map(
    Array.from(
      html.matchAll(/<[^>]+ id="([^"]+)"[^>]*>/g),
      ([tag, id]) =>
        [
          id,
          {
            hidden: /\bhidden\b/.test(tag),
            textContent: '',
            addEventListener() {},
            replaceChildren() {},
          },
        ] as const,
    ),
  )
  const fetch = vi.fn(async () => ({
    ok: status === 200,
    status,
    json: async () => ({
      callsignId: 'default-instance',
      callsign: 'BI1KBU',
      senderCallsign: 'BI1KBU',
      recipientCallsign: 'BG1ABC',
      cards: [],
    }),
  }))
  runInNewContext(resource('static/receipt.js'), {
    URLSearchParams,
    fetch,
    document: { getElementById: (id: string) => nodes.get(id) },
    window: { location: { hash, search }, addEventListener() {} },
  })
  return { fetch, nodes }
}

it.each(['?cardId=OLD-1', '?cid=OLD-1'])('旧卡号 %s 仅展示升级说明', (search) => {
  const { fetch, nodes } = loadReceipt(search, '')
  expect(nodes.get('message')?.textContent).toContain('请联系发卡方获取新版专属链接')
  expect(nodes.get('content')?.hidden).toBe(true)
  expect(fetch).not.toHaveBeenCalled()
})

it('普通签收入口解析默认发卡呼号后显示编号查询表单', async () => {
  const { fetch, nodes } = loadReceipt('', '')
  await vi.waitFor(() => expect(nodes.get('entry')?.hidden).toBe(false))
  expect(nodes.get('entry-sender')?.textContent).toBe('BI1KBU')
  expect(nodes.get('content')?.hidden).toBe(true)
  expect(fetch).toHaveBeenCalledExactlyOnceWith(
    '/apis/api.qsl.halo.run/v1alpha1/receipt/entry',
    expect.objectContaining({ method: 'POST', body: '{}' }),
  )
})

it('旧网址参数与新版片段同时存在时，只提交片段中的新版凭据', async () => {
  const token = 't'.repeat(43)
  const { fetch, nodes } = loadReceipt('?cardId=OLD-1', `#parcel-1/group-1/${token}`)
  await vi.waitFor(() => expect(nodes.get('content')?.hidden).toBe(false))
  expect(fetch).toHaveBeenCalledExactlyOnceWith(
    '/apis/api.qsl.halo.run/v1alpha1/receipt/view',
    expect.objectContaining({
      method: 'POST',
      body: JSON.stringify({ parcelId: 'parcel-1', groupId: 'group-1', token }),
    }),
  )
})

it('无效的新版片段与旧卡号并存时，仍只有升级说明', async () => {
  const { fetch, nodes } = loadReceipt('?cid=OLD-1', '#parcel-1/group-1/invalid', 404)
  await vi.waitFor(() =>
    expect(nodes.get('message')?.textContent).toContain('请联系发卡方获取新版专属链接'),
  )
  expect(fetch).toHaveBeenCalledTimes(1)
  expect(nodes.get('content')?.hidden).toBe(true)
  expect(nodes.get('retry')?.hidden).toBe(true)
})
