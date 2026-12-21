import { IconExchange, IconSearch, IconSendPlaneFill } from '@halo-dev/components'
import {
  Extension,
  Plugin,
  ToolboxItem,
  type Editor,
  type ExtensionOptions,
  type PMNode,
} from '@halo-dev/richtext-editor'
import { Decoration, DecorationSet } from '@tiptap/pm/view'
import { markRaw } from 'vue'
import './shortcodeEditor.css'

const cards = [
  { code: 'qsl-card', title: 'QSL 查询卡片', icon: IconSearch, keywords: ['查询', '卡片', 'card'] },
  {
    code: 'qsl-receipt-card',
    title: 'QSL 签收卡片',
    icon: IconSendPlaneFill,
    keywords: ['签收', '回执', 'receipt'],
  },
  {
    code: 'qsl-online-exchange-card',
    title: '线上换卡申请卡片',
    icon: IconExchange,
    keywords: ['线上换卡', '申请', 'exchange'],
  },
  {
    code: 'qsl-offline-exchange-card',
    title: '线下换卡确认卡片',
    icon: IconExchange,
    keywords: ['线下换卡', '确认', 'exchange'],
  },
]

function preview(text: string) {
  const match = /^\[([\w-]+)(\s[^\]]*)?\]$/.exec(text.trim())
  if (!match) return
  const card = cards.find((item) => item.code === match[1].toLowerCase())
  if (!card) return

  const attributes = new Map<string, string>()
  for (const attr of (match[2] || '').matchAll(/\s([\w-]+)\s*=\s*(?:"([^"]*)"|'([^']*)'|(\S+))/g)) {
    attributes.set(attr[1].toLowerCase(), (attr[2] ?? attr[3] ?? attr[4]).trim())
  }
  const details: string[] = []
  const legacy = attributes.get('cardid')
  const scope = attributes.get('callsignid')
  const call = attributes.get('callsign')
  if (card.code !== 'qsl-card' && legacy && /^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$/.test(legacy)) {
    details.push(`旧卡号 ${legacy} · 链接已停用`)
  } else if (card.code === 'qsl-offline-exchange-card') {
    details.push('线下换卡暂未开放')
  } else {
    if (scope) details.push(`发卡实例：${scope}`)
    if (card.code === 'qsl-receipt-card') details.push('收件呼号与虚拟包裹编号')
    else if (call) details.push(`呼号：${call.toUpperCase()}`)
  }
  return { title: card.title, subtitle: details.join(' · ') }
}

function insertCard(editor: Editor, code: string) {
  editor
    .chain()
    .focus()
    .insertContent({
      type: 'paragraph',
      content: [{ type: 'text', text: `[${code}]` }],
    })
    .run()
}

// Decorations leave the original shortcode in the saved document and undo history.
function decorations(doc: PMNode) {
  const items: Decoration[] = []
  doc.descendants((node, pos) => {
    if (node.type.name !== 'paragraph' || !node.childCount) return
    if (node.childCount !== 1 || !node.firstChild?.isText) return false
    const card = preview(node.textContent)
    if (!card) return false
    const from = pos + 1
    items.push(
      Decoration.inline(from, from + node.content.size, { class: 'qsl-shortcode-source' }),
      Decoration.widget(
        from,
        (view, getPos) => {
          const widget = document.createElement('span')
          widget.className = 'qsl-shortcode-preview'
          const label = document.createElement('span')
          label.textContent = card.title
          if (card.subtitle) {
            const details = document.createElement('small')
            details.textContent = card.subtitle
            label.append(details)
          }
          const remove = document.createElement('button')
          remove.type = 'button'
          remove.textContent = '删除'
          remove.setAttribute('aria-label', `删除${card.title}`)
          remove.addEventListener('click', (event) => {
            event.preventDefault()
            event.stopPropagation()
            const current = getPos()
            if (current === undefined || !view.editable) return
            const at = view.state.doc.resolve(current)
            view.dispatch(view.state.tr.delete(at.before(), at.after()))
            view.focus()
          })
          widget.append(label, remove)
          return widget
        },
        { side: -1, ignoreSelection: true, key: node.textContent },
      ),
    )
    return false
  })
  return DecorationSet.create(doc, items)
}

export const qslShortcodeExtension = Extension.create<ExtensionOptions>({
  name: 'qsl-application-shortcodes',
  addOptions() {
    return {
      getToolboxItems: ({ editor }) =>
        cards.map((card, index) => ({
          priority: 95 + index,
          component: markRaw(ToolboxItem),
          props: {
            editor,
            icon: markRaw(card.icon),
            title: `插入 ${card.title}`,
            description:
              card.code === 'qsl-offline-exchange-card'
                ? '显示线下换卡暂未开放说明'
                : `[${card.code}]`,
            action: () => insertCard(editor, card.code),
          },
        })),
      getCommandMenuItems: () =>
        cards.map((card, index) => ({
          priority: 150 + index,
          icon: markRaw(card.icon),
          title: `插入 ${card.title}`,
          keywords: ['qsl', ...card.keywords],
          command: ({ editor, range }) => {
            editor.chain().focus().deleteRange(range).insertContent(`[${card.code}]`).run()
          },
        })),
    }
  },
  addProseMirrorPlugins() {
    return [
      new Plugin<DecorationSet>({
        state: {
          init: (_, state) => decorations(state.doc),
          apply: (tr, previous) => (tr.docChanged ? decorations(tr.doc) : previous),
        },
        props: {
          decorations(state) {
            return this.getState(state)
          },
        },
      }),
    ]
  },
})
