import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'
import { readManual } from './manual-content'

const source = readFileSync(
  new URL('../../docs/operations/workflow-manual.md', import.meta.url),
  'utf8',
)
const licensesSource = readFileSync(
  new URL('../../docs/operations/open-source-licenses.md', import.meta.url),
  'utf8',
)

describe('bundled workflow manual', () => {
  it('includes every scenario once and keeps all chapter links usable', () => {
    const chapters = readManual(source)
    const allChapters = [...chapters, ...readManual(licensesSource, '开源项目与许可')]
    const html = chapters.map((chapter) => chapter.html).join('\n')
    expect(chapters).toHaveLength(19)
    expect(allChapters).toHaveLength(20)
    expect(new Set(allChapters.map((chapter) => chapter.id)).size).toBe(allChapters.length)
    const scenarios = [...source.matchAll(/^### (\d+\.\d+ .+)$/gm)].map((match) => match[1])
    expect(scenarios).toHaveLength(57)
    for (const scenario of scenarios) expect(html.split(`<h3>${scenario}</h3>`)).toHaveLength(2)
    for (const [, href] of html.matchAll(/href="([^"]+)"/g)) {
      expect(allChapters.some((chapter) => `#${chapter.id}` === decodeURIComponent(href))).toBe(
        true,
      )
    }
    expect(html).not.toContain('文档维护依据')
    expect(html).not.toContain('待用户确认')
    expect(html).toContain('<table>')
    expect(html).toContain('卡片制作、实际交寄和对方收件是三件事')
  })

  it('从快速索引可找到认领审核邮箱的设置说明', () => {
    const chapters = readManual(source)
    const chapter = chapters.find((item) => item.id === '18-维护本人的呼号档案与邀请注册')
    expect(chapters[0].html).toContain(`<a href="#${encodeURI(chapter!.id)}">设置审核收件邮箱</a>`)
    for (const label of [
      '18.4 设置呼号认领的审核邮箱',
      '超级管理员',
      '认领审核',
      '统一审核邮箱',
      '审核收件邮箱',
      '保存审核邮箱',
    ]) {
      expect(chapter?.html).toContain(label)
    }
  })

  it('bundles electronic card preparation, confirmation and manual recovery instructions', () => {
    const chapter = readManual(source).find((item) => item.id === '17-电子卡设计与邮件发送')
    expect(chapter).toBeDefined()
    for (const instruction of [
      '设计电子卡图模板',
      '单独准备邮件文字模板',
      '配置QRZ来源并人工选择邮箱',
      '生成待确认制卡任务',
      '生成待确认发卡任务',
      '随信附上已保存的原图',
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
