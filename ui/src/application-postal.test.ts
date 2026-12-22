import { readFileSync } from 'node:fs'
import { runInNewContext } from 'node:vm'
import { expect, it, vi } from 'vitest'

const resource = (name: string) =>
  readFileSync(new URL(`../../src/main/resources/${name}`, import.meta.url), 'utf8')

it.each(['qsl', 'online', 'correction'])('%s 的地址栏拦截含内部换行的粘贴，不合并行', (page) => {
  const html = resource('application-' + page + '.html')
  expect(html).toContain('/assets/application-postal.js?v=@qslPluginVersion@')
  const inputs = new Map<string, (e: ClipboardEvent) => void>()
  const setCustomValidity = vi.fn()
  const reportValidity = vi.fn()
  const document = {
    body: { dataset: { kind: page === 'qsl' ? 'QSL' : undefined } },
    getElementById: (id: string) => ({
      addEventListener: (name: string, handler: (e: ClipboardEvent) => void) => {
        if (name === 'paste') inputs.set(id, handler)
      },
      setCustomValidity,
      reportValidity,
    }),
  }
  const bindPostalSuggestions = vi.fn()
  const script = resource('static/application-postal.js')
  expect(script).toContain("from './postal-suggestions.js?v=@qslPluginVersion@'")
  runInNewContext(script.slice(script.indexOf('\n')), { document, bindPostalSuggestions })
  expect(bindPostalSuggestions).toHaveBeenCalledTimes(2)
  expect(inputs.size).toBe(6)
  for (const [id, paste] of inputs) {
    expect(html).toContain('id="' + id + '"')
    const preventDefault = vi.fn()
    const send = (text: string) =>
      paste({ clipboardData: { getData: () => text }, preventDefault } as unknown as ClipboardEvent)
    send('示例路  12号\n')
    expect(preventDefault).not.toHaveBeenCalled()
    send('北京市海淀区\r\n示例路12号')
    expect(preventDefault).toHaveBeenCalledOnce()
  }
  expect(reportValidity).toHaveBeenCalledTimes(6)
  expect(setCustomValidity).toHaveBeenLastCalledWith('')
})
