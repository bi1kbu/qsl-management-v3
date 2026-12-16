import { readFileSync } from 'node:fs'
import { ModuleKind, ScriptTarget, transpileModule } from 'typescript'
import { expect, it } from 'vitest'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import { renderToString } from 'vue/server-renderer'

const filename = 'CardFlowChart.vue'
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
  if (name === '@halo-dev/components')
    return {
      VEmpty: vue.defineComponent({
        props: ['title', 'message'],
        setup: (props) => () => vue.h('p', `${props.title} ${props.message}`),
      }),
    }
  throw new Error(`Unexpected chart dependency ${name}`)
}, exports)

type Month = { month: string; sent: number; received: number }
const render = (months: readonly Month[]) =>
  renderToString(vue.createSSRApp({ render: () => vue.h(exports.default, { months }) }))
const rows = (html: string) =>
  Array.from(
    html.matchAll(
      /<tr>\s*<th scope="row"[^>]*>([^<]+)<\/th>\s*<td>([^<]+)<\/td>\s*<td>([^<]+)<\/td>\s*<\/tr>/g,
    ),
    ([, month, sent, received]) => [month, sent, received],
  )
const lines = (html: string) =>
  Array.from(html.matchAll(/<polyline points="([^"]*)"/g), ([, points]) =>
    points.split(' ').map((point) => point.split(',').map(Number)),
  )

it('空月份明确显示空结果，不绘制虚构月份或数量', async () => {
  const html = await render([])
  expect(html).toContain('暂无月度数据')
  expect(html).not.toContain('<svg')
  expect(html).not.toContain('<table')
})

it('保留跨年的 UTC 月份和精确收发数字，图例与表格明确不同单位', async () => {
  const months = [
    { month: '2026-12', sent: 5, received: 3 },
    { month: '2027-01', sent: 0, received: 7 },
  ]
  const html = await render(months)
  expect(rows(html)).toEqual([
    ['2026-12', '5', '3'],
    ['2027-01', '0', '7'],
  ])
  expect(html).toContain('发出（张次）')
  expect(html).toContain('收到（件）')
  expect(html).toContain('月份（UTC）')
  expect(html).toContain('role="img"')
  expect(html).toContain('详细数量见下表')
  expect(html).toContain('2026-12：发出 5 张次')
  expect(html).toContain('2027-01：收到 7 件')
  expect(lines(html)).toHaveLength(2)
  expect(lines(html).every((points) => points.length === 2)).toBe(true)
  expect(months).toEqual([
    { month: '2026-12', sent: 5, received: 3 },
    { month: '2027-01', sent: 0, received: 7 },
  ])
})

it('全零月份保留零值和水平折线，并明确无收发记录', async () => {
  const html = await render([
    { month: '2026-01', sent: 0, received: 0 },
    { month: '2026-02', sent: 0, received: 0 },
  ])
  expect(html).toContain('所选月份暂无收发记录')
  expect(rows(html)).toEqual([
    ['2026-01', '0', '0'],
    ['2026-02', '0', '0'],
  ])
  const points = lines(html).flat()
  expect(points.every(([x, y]) => Number.isFinite(x) && Number.isFinite(y))).toBe(true)
  expect(new Set(points.map(([, y]) => y)).size).toBe(1)
})

it('单月有可见数据点，图形坐标不会除零', async () => {
  const html = await render([{ month: '2026-02', sent: 2, received: 1 }])
  expect(rows(html)).toEqual([['2026-02', '2', '1']])
  expect(html).toContain('<circle')
  expect(html).toContain('<rect')
  const [sent, received] = lines(html)
  expect(sent).toHaveLength(1)
  expect(received).toHaveLength(1)
  expect(sent[0][0]).toBe(received[0][0])
  expect(sent[0][1]).toBeLessThan(received[0][1])
  expect(html).not.toMatch(/NaN|Infinity/)
})

it('大数量保留完整数字，所有数据点位于图表范围内', async () => {
  const html = await render([
    { month: '2026-01', sent: 987654321, received: 1234567890 },
    { month: '2026-02', sent: 0, received: 50 },
  ])
  expect(rows(html)).toEqual([
    ['2026-01', '987,654,321', '1,234,567,890'],
    ['2026-02', '0', '50'],
  ])
  const [, width, height] = html.match(/viewBox="0 0 ([\d.]+) ([\d.]+)"/)!
  for (const [x, y] of lines(html).flat()) {
    expect(x).toBeGreaterThan(0)
    expect(x).toBeLessThan(Number(width))
    expect(y).toBeGreaterThan(0)
    expect(y).toBeLessThan(Number(height))
  }
  expect(html).not.toMatch(/NaN|Infinity/)
})
