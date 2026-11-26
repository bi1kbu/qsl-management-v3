import { readFileSync } from 'node:fs'
import * as vue from 'vue'
import { renderToString } from 'vue/server-renderer'
import { compileScript, parse } from 'vue/compiler-sfc'
import { ModuleKind, transpileModule } from 'typescript'
import { expect, it, vi } from 'vitest'
import { readManual } from './manual-content'

const filename = 'UserManual.vue'
const source = readFileSync(new URL(`./views/${filename}`, import.meta.url), 'utf8')
const script = compileScript(parse(source, { filename }).descriptor, {
  id: filename,
  inlineTemplate: true,
})
const compiled = transpileModule(script.content, {
  compilerOptions: { module: ModuleKind.CommonJS },
}).outputText

async function renderManual(hash: string, harmonyLicense?: string) {
  const Container = vue.defineComponent({
    setup(_props, { slots }) {
      return () => vue.h('section', [slots.header?.(), slots.default?.(), slots.footer?.()])
    },
  })
  const RouterLink = vue.defineComponent({
    props: ['to'],
    setup(props, { attrs, slots }) {
      return () => vue.h('a', { ...attrs, href: props.to.hash }, slots.default?.())
    },
  })
  const modules: Record<string, unknown> = {
    vue,
    'vue-router': {
      RouterLink,
      useRoute: () => ({ path: '/qsl-manual', query: {}, hash }),
      useRouter: () => ({ push: vi.fn() }),
    },
    '@halo-dev/components': {
      IconBookRead: Container,
      VButton: Container,
      VCard: Container,
      VPageHeader: Container,
    },
    '../components/PageHeaderContext.vue': { default: Container },
    '../manual-content': { readManual },
  }
  const exports = {} as { default: vue.Component }
  new Function('require', 'exports', compiled)((name: string) => {
    if (name.endsWith('?raw')) {
      const text = readFileSync(
        new URL(name.slice(0, -4), new URL('./views/', import.meta.url)),
        'utf8',
      )
      return {
        default:
          harmonyLicense !== undefined && name.endsWith('LICENSE-HarmonyOS-Sans.txt?raw')
            ? harmonyLicense
            : text,
      }
    }
    if (!(name in modules)) throw new Error(`Unexpected manual dependency ${name}`)
    return modules[name]
  }, exports)
  return renderToString(vue.createSSRApp(exports.default))
}

it('使用手册原有目录增加一个许可章节，普通操作章节不展示许可全文', async () => {
  const html = await renderManual('')
  expect(html).toContain('href="#开源项目与许可"')
  expect(html).toContain('aria-label="快速找到要做的事"')
  expect(html).not.toContain('<details')
})

it('通过手册章节链接查看集中说明及三组随包许可全文', async () => {
  const html = await renderManual('#开源项目与许可')
  expect(html).toContain('aria-label="开源项目与许可"')
  expect(html).toContain('Noto Sans Mono CJK SC')
  expect(html).toContain('HarmonyOS Sans SC')
  expect(html.match(/<details\b/g)).toHaveLength(3)
  expect(html).toContain('SIL OPEN FONT LICENSE')
  expect(html).toContain('HarmonyOS Sans Fonts License Agreement')
  expect(html).toContain('随插件分发的第三方组件许可')
})

it('许可全文以文本原样展示，不执行其中的 HTML', async () => {
  const html = await renderManual('#开源项目与许可', '<script>alert(1)</script>\nLicense & terms')
  expect(html).toContain('&lt;script&gt;alert(1)&lt;/script&gt;\nLicense &amp; terms')
  expect(html).not.toContain('<script>')
})
