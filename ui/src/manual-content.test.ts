import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'
import { readManual } from './manual-content'

const source = readFileSync(
  new URL('../../docs/operations/workflow-manual.md', import.meta.url),
  'utf8',
)

describe('bundled workflow manual', () => {
  it('includes every scenario once and keeps all chapter links usable', () => {
    const chapters = readManual(source)
    const html = chapters.map((chapter) => chapter.html).join('\n')
    expect(chapters).toHaveLength(19)
    expect(new Set(chapters.map((chapter) => chapter.id)).size).toBe(chapters.length)
    const scenarios = [...source.matchAll(/^### (\d+\.\d+ .+)$/gm)].map((match) => match[1])
    expect(scenarios).toHaveLength(55)
    for (const scenario of scenarios) expect(html.split(`<h3>${scenario}</h3>`)).toHaveLength(2)
    for (const [, href] of html.matchAll(/href="([^"]+)"/g)) {
      expect(chapters.some((chapter) => `#${chapter.id}` === decodeURIComponent(href))).toBe(true)
    }
    expect(html).not.toContain('文档维护依据')
    expect(html).not.toContain('待用户确认')
    expect(html).toContain('<table>')
    expect(html).toContain('卡片制作、实际交寄和对方收件是三件事')
  })

  it('bundles electronic card preparation, confirmation and manual recovery instructions', () => {
    const chapter = readManual(source).find((item) => item.id === '17-电子卡设计与邮件发送')
    expect(chapter).toBeDefined()
    for (const instruction of [
      '设计电子卡图模板',
      '单独准备邮件文字模板',
      '配置QRZ来源并人工选择邮箱',
      '生成待确认任务',
      '继续未完成项',
      '覆盖未发卡图',
      '接受可能重复投递的风险',
      '知悉图片链接的人可以直接查看',
    ]) {
      expect(chapter?.html).toContain(instruction)
    }
  })

  it('does not render embedded HTML or unsafe links', () => {
    const [chapter] = readManual(
      '<!-- manual:start -->\n<script>alert(1)</script>\n[x](javascript:alert(1))\n<!-- manual:end -->',
    )
    expect(chapter.html).not.toContain('<script>')
    expect(chapter.html).not.toContain('href=')
  })
})
