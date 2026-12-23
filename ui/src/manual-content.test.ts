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
    expect(chapters).toHaveLength(22)
    expect(allChapters).toHaveLength(23)
    const ids = allChapters.flatMap((chapter) => [chapter.id, ...chapter.sectionIds])
    expect(new Set(ids).size).toBe(ids.length)
    const scenarios = [...source.matchAll(/^### (\d+\.\d+ .+)$/gm)].map((match) => match[1])
    expect(scenarios).toHaveLength(76)
    expect(scenarios).toContain('7.4 共享套打模板和打印机标定')
    expect(scenarios).toContain('12.10 参与用户体验改善计划与查看上报日志')
    for (const scenario of scenarios) expect(html.split(`>${scenario}</h3>`)).toHaveLength(2)
    for (const [, hash] of html.matchAll(/href="#([^"]+)"/g)) {
      expect(ids, hash).toContain(decodeURIComponent(hash))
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
      expect(text).not.toMatch(/软删|对方不能自行提交申请|一次确认开始连续制卡发送/)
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

  it('纸卡通知章节可从快速索引进入，并区分人工确认、按组投递与不可重发结果', () => {
    const chapters = readManual(source)
    const chapterId = '20-纸卡邮件通知'
    const chapter = chapters.find((item) => item.id === chapterId)
    expect(chapter).toBeDefined()
    expect(chapters[0].html).toContain(`<a href="#${encodeURI(chapterId)}">纸卡邮件通知</a>`)
    expect(chapter?.sectionIds).toEqual([
      '201-选择本呼号的通知方式',
      '202-确认收件邮箱',
      '203-发送跳过和测试',
      '204-理解发送结果',
    ])
    for (const instruction of [
      '实体卡片 → 纸卡邮件',
      '首次使用均为手动发送',
      '系统设置 → 纸卡自动通知',
      '核对本次地址后勾选确认',
      '按组分别通知',
      '单封发送或选择多条批量发送',
      'SMTP服务器已接受',
      '不等于对方已经收到',
      '失败和结果未知的记录仅供查询，不能重发',
      '补记审计只补记录，不会重新发送邮件',
    ])
      expect(chapter?.html).toContain(instruction)
  })

  it('does not render embedded HTML or unsafe links', () => {
    const [chapter] = readManual(
      '<!-- manual:start -->\n<script>alert(1)</script>\n[x](javascript:alert(1))\n<!-- manual:end -->',
    )
    expect(chapter.html).not.toContain('<script>')
    expect(chapter.html).not.toContain('href=')
  })
})
