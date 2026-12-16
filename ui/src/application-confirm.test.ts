import { readFileSync } from 'node:fs'
import { runInNewContext } from 'node:vm'
import { expect, it, vi } from 'vitest'

const resource = (name: string) =>
  readFileSync(new URL(`../../src/main/resources/${name}`, import.meta.url), 'utf8')
const script = resource('static/application-confirm.js')
type ConfirmOptions = {
  message: string
  confirmLabel?: string
  cancelLabel?: string
  intent: 'discard' | 'submit'
}
type TestEvent = { preventDefault: () => void }

function page() {
  let activeElement: Element | null = null
  let openingError: Error | null = null
  // This DOM covers the component's lifecycle; browser focus trapping is verified separately.
  class Element {
    children: Element[] = []
    parent: Element | null = null
    textContent = ''
    className = ''
    id = ''
    type = ''
    autofocus = false
    open = false
    dataset: Record<string, string> = {}
    attributes = new Map<string, string>()
    listeners = new Map<string, ((event: TestEvent) => unknown)[]>()
    constructor(public tagName: string) {}
    append(...children: Element[]) {
      for (const child of children) child.parent = this
      this.children.push(...children)
    }
    remove() {
      if (this.parent) this.parent.children = this.parent.children.filter((child) => child !== this)
      this.parent = null
    }
    setAttribute(name: string, value: string) {
      this.attributes.set(name, value)
    }
    addEventListener(name: string, handler: (event: TestEvent) => unknown) {
      this.listeners.set(name, [...(this.listeners.get(name) || []), handler])
    }
    fire(name: string) {
      const event = { preventDefault: vi.fn() }
      for (const handler of this.listeners.get(name) || []) handler(event)
      return event
    }
    showModal() {
      if (openingError) throw openingError
      this.open = true
    }
    close() {
      this.open = false
      queueMicrotask(() => this.fire('close'))
    }
    focus = vi.fn(() => {
      activeElement = this
    })
    get isConnected(): boolean {
      return this.tagName === 'body' || !!this.parent?.isConnected
    }
    all(tag: string): Element[] {
      return this.children.flatMap((child) => [
        ...(child.tagName === tag ? [child] : []),
        ...child.all(tag),
      ])
    }
    set innerHTML(_value: string) {
      throw new Error('Untrusted HTML must never be rendered')
    }
  }
  const body = new Element('body')
  const trigger = new Element('button')
  body.append(trigger)
  trigger.focus()
  const window = {} as { qslConfirm: (options: ConfirmOptions) => Promise<boolean> }
  runInNewContext(script, {
    window,
    document: {
      body,
      get activeElement() {
        return activeElement
      },
      createElement: (tag: string) => new Element(tag),
    },
  })
  return {
    confirm: window.qslConfirm,
    body,
    trigger,
    activeElement: () => activeElement,
    failOpening: (error: Error | null) => (openingError = error),
    dialog: () => body.all('dialog')[0],
  }
}

it('以纯文本展示消息和按钮，初始聚焦取消，确认只完成一次并恢复触发焦点', async () => {
  const view = page()
  const message = '<img src=x onerror=attack()>\n未保存的输入将丢失。'
  const confirmLabel = '<b>重新读取</b>'
  const cancelLabel = '<b>保留输入</b>'
  const result = view.confirm({ message, confirmLabel, cancelLabel, intent: 'discard' })
  const dialog = view.dialog()
  const [cancel, confirm] = dialog.all('button')
  expect(dialog.open).toBe(true)
  expect(dialog.attributes.get('aria-labelledby')).toBe(dialog.all('h2')[0].id)
  expect(dialog.attributes.get('aria-describedby')).toBe(dialog.all('p')[0].id)
  expect(dialog.all('h2')[0].textContent).toBe(confirmLabel)
  expect(dialog.all('p')[0].textContent).toBe(message)
  expect(cancel.textContent).toBe(cancelLabel)
  expect(confirm.textContent).toBe(confirmLabel)
  expect([cancel.type, confirm.type]).toEqual(['button', 'button'])
  expect(dialog.dataset.intent).toBe('discard')
  expect(view.activeElement()).toBe(cancel)
  confirm.fire('click')
  confirm.fire('click')
  cancel.fire('click')
  expect(await result).toBe(true)
  expect(view.body.all('dialog')).toHaveLength(0)
  expect(view.activeElement()).toBe(view.trigger)
  expect(view.trigger.focus).toHaveBeenCalledTimes(2)
})

it.each(['button', 'escape', 'close'])('%s取消不确认操作并恢复焦点', async (action) => {
  const view = page()
  const result = view.confirm({ message: '确认提交？', intent: 'submit' })
  const dialog = view.dialog()
  expect(dialog.dataset.intent).toBe('submit')
  expect(dialog.all('button').map((button) => button.textContent)).toEqual(['取消', '确认'])
  if (action === 'button') dialog.all('button')[0].fire('click')
  if (action === 'escape') expect(dialog.fire('cancel').preventDefault).toHaveBeenCalledOnce()
  if (action === 'close') dialog.close()
  expect(await result).toBe(false)
  expect(view.body.all('dialog')).toHaveLength(0)
  expect(view.activeElement()).toBe(view.trigger)
})

it('重复调用直接取消且不覆盖当前内容，旧close事件不影响新确认', async () => {
  const view = page()
  const first = view.confirm({ message: '第一次', intent: 'discard' })
  expect(await view.confirm({ message: '重复调用', intent: 'submit' })).toBe(false)
  expect(view.body.all('dialog')).toHaveLength(1)
  expect(view.dialog().all('p')[0].textContent).toBe('第一次')
  view.dialog().all('button')[1].fire('click')
  const second = view.confirm({ message: '第二次', intent: 'submit' })
  expect(await first).toBe(true)
  expect(view.dialog().open).toBe(true)
  expect(view.dialog().all('p')[0].textContent).toBe('第二次')
  expect(await view.confirm({ message: '仍在确认', intent: 'submit' })).toBe(false)
  view.dialog().all('button')[0].fire('click')
  expect(await second).toBe(false)
})

it('触发元素已移除时不向已离开页面的元素恢复焦点', async () => {
  const view = page()
  const result = view.confirm({ message: '确认提交？', intent: 'submit' })
  view.trigger.remove()
  view.dialog().all('button')[0].fire('click')
  expect(await result).toBe(false)
  expect(view.trigger.focus).toHaveBeenCalledTimes(1)
})

it('无法打开时暴露错误并清理组件，允许下一次正常打开', async () => {
  const view = page()
  const error = new Error('Cannot open dialog')
  view.failOpening(error)
  await expect(view.confirm({ message: '第一次', intent: 'submit' })).rejects.toBe(error)
  expect(view.body.all('dialog')).toHaveLength(0)
  view.failOpening(null)
  const result = view.confirm({ message: '再次打开', intent: 'submit' })
  view.dialog().all('button')[1].fire('click')
  expect(await result).toBe(true)
})

it.each(['online', 'qsl', 'correction'])('%s页按版本先加载共享确认组件再加载业务脚本', (name) => {
  const html = resource(`application-${name}.html`)
  const componentScript =
    '<script src="/plugins/qsl-management-v3/assets/application-confirm.js?v=@qslPluginVersion@" defer></script>'
  expect(html).toContain(componentScript)
  expect(html).toContain(
    '<link rel="stylesheet" href="/plugins/qsl-management-v3/assets/application-confirm.css?v=@qslPluginVersion@">',
  )
  const businessScript = name === 'correction' ? 'application-public.js' : 'application-request.js'
  expect(html.indexOf(componentScript)).toBeLessThan(html.indexOf(businessScript))
})
