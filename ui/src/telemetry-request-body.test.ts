import { readFileSync } from 'node:fs'
import { ModuleKind, ScriptTarget, transpileModule } from 'typescript'
import { expect, it } from 'vitest'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import { renderToString } from 'vue/server-renderer'

const filename = 'TelemetryRequestBody.vue'
const source = readFileSync(new URL(`./components/${filename}`, import.meta.url), 'utf8')
const script = compileScript(parse(source, { filename }).descriptor, {
  id: filename,
  inlineTemplate: true,
})
const compiled = transpileModule(script.content, {
  compilerOptions: { module: ModuleKind.CommonJS, target: ScriptTarget.ES2022 },
}).outputText
const exports = {} as { default: vue.Component }
new Function('require', 'exports', compiled)((name: string) => {
  if (name === 'vue') return vue
  throw new Error('报文组件依赖异常')
}, exports)

const requestBody = '{ "reportId":"<b>编号</b>", "revision":9007199254740993 }'
const render = (status = {}) =>
  renderToString(
    vue.createSSRApp({
      render: () => vue.h(exports.default, { data: { requestBody, ...status } }),
    }),
  )

it('预览报文默认折叠，保留原文中的空格和大整数，并转义标签', async () => {
  const html = await render()
  expect(html).toContain('查看报文原文')
  expect(html).not.toMatch(/<details[^>]*\sopen\b/)
  expect(html).toContain('仅供预览，未发送')
  expect(html).toContain('不含请求头或密钥')
  expect(html).toContain(
    '{ &quot;reportId&quot;:&quot;&lt;b&gt;编号&lt;/b&gt;&quot;, &quot;revision&quot;:9007199254740993 }',
  )
  expect(html).not.toContain('<b>编号</b>')
})

it.each([
  ['UNKNOWN', 0, '尚未发送'],
  ['UNKNOWN', 1, '尚未确认收到'],
  ['FAILED', 4, '尚未确认收到'],
  ['CANCELLED', 1, '尚未确认收到'],
  ['SUCCEEDED', 1, '已确认收到'],
])('按接收结果说明报文，%s 尝试 %i 次', async (outcome, attemptCount, hint) => {
  const html = await render({ outcome, attemptCount })
  expect(html).toContain(hint)
  expect(html).not.toContain('仅供预览')
})
