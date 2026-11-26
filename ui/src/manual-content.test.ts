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
const quickStart = readFileSync(
  new URL('../../docs/operations/user-guide.md', import.meta.url),
  'utf8',
)

describe('bundled workflow manual', () => {
  it('includes every scenario once and keeps all chapter links usable', () => {
    const chapters = readManual(source)
    const allChapters = [...chapters, ...readManual(licensesSource, '开源项目与许可')]
    const html = chapters.map((chapter) => chapter.html).join('\n')
    expect(chapters).toHaveLength(19)
    expect(allChapters).toHaveLength(20)
    const ids = allChapters.flatMap((chapter) => [chapter.id, ...chapter.sectionIds])
    expect(new Set(ids).size).toBe(ids.length)
    const scenarios = [...source.matchAll(/^### (\d+\.\d+ .+)$/gm)].map((match) => match[1])
    expect(scenarios).toHaveLength(59)
    for (const scenario of scenarios) expect(html.split(`>${scenario}</h3>`)).toHaveLength(2)
    for (const [, href] of html.matchAll(/href="([^"]+)"/g)) {
      expect(ids, href).toContain(decodeURIComponent(href).slice(1))
    }
    for (const [, hash] of quickStart.matchAll(/\]\(workflow-manual\.md#([^\)]+)\)/g))
      expect(ids).toContain(hash)
    expect(html).not.toContain('文档维护依据')
    expect(html).not.toContain('待用户确认')
    expect(html).toContain('<table>')
    expect(html).toContain('卡片制作、实际交寄和对方收件是三件事')
  })

  it('从快速索引可找到认领审核邮箱的设置说明', () => {
    const chapters = readManual(source)
    const chapter = chapters.find((item) => item.id === '18-维护本人的呼号档案与邀请注册')
    const sectionId = '184-设置呼号认领的审核邮箱'
    expect(chapter?.sectionIds).toContain(sectionId)
    expect(chapters[0].html).toContain(`<a href="#${encodeURI(sectionId)}">设置审核收件邮箱</a>`)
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

  it('用同一流程解释邀请认领与电子卡操作，并集中说明删除后的管理动作', () => {
    const chapters = readManual(source)
    const management = chapters.find((chapter) => chapter.id === '12-管理核查与备份恢复')!
    expect(management.sectionIds).toContain('126-查阅与恢复已删除记录')
    expect(management.html).toContain('已删除的通联、卡片、卡款和收到的实物记录无法撤销删除')
    for (const text of [source, quickStart]) {
      expect(text).not.toMatch(/软删除|软删|对方不能自行提交申请|一次确认开始连续制卡发送/)
      expect(text).toContain('已完成认领')
      expect(text).toContain('生成待确认制卡任务')
      expect(text).toContain('生成待确认发卡任务')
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
