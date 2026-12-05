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

async function renderManual(hash: string, customNotices?: string) {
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
          customNotices !== undefined && name.endsWith('THIRD-PARTY-NOTICES.txt?raw')
            ? customNotices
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

it('通过手册章节链接查看默认字体和随包组件许可全文', async () => {
  const html = await renderManual('#开源项目与许可')
  expect(html).toContain('aria-label="开源项目与许可"')
  expect(html).toContain('电子卡字体')
  expect(html).toContain('Noto Sans Mono CJK SC')
  expect(html).toContain('SIL OPEN FONT LICENSE')
  expect(html.match(/<details\b/g)).toHaveLength(2)
  expect(html).toContain('随插件分发的第三方组件许可')
})

it('直接打开审核邮箱的小节链接时选中对应章节和正文锚点', async () => {
  const id = '184-设置呼号认领的审核邮箱'
  const html = await renderManual(`#${id}`)
  expect(html).toContain('aria-label="18. 维护本人的呼号档案与邀请注册"')
  expect(html).toContain(`<h3 id="${id}" tabindex="-1">18.4 设置呼号认领的审核邮箱</h3>`)
  expect(html).toContain('aria-current="page"')
})

it('迁移说明中的回退链接打开使用手册的回退步骤', async () => {
  const id = '128-迁移执行前回退到-2x'
  const html = await renderManual(`#${id}`)
  expect(html).toContain('aria-label="12. 管理、核查与备份恢复"')
  expect(html).toContain(`<h3 id="${id}" tabindex="-1">12.8 迁移执行前回退到 2.x</h3>`)
  expect(html).toContain('升级前的 Halo 整站备份')
})

it('许可全文以文本原样展示，不执行其中的 HTML', async () => {
  const html = await renderManual('#开源项目与许可', '<script>alert(1)</script>\nLicense & terms')
  expect(html).toContain('&lt;script&gt;alert(1)&lt;/script&gt;\nLicense &amp; terms')
  expect(html).not.toContain('<script>')
})
