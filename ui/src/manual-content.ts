import MarkdownIt from 'markdown-it'

export interface ManualChapter {
  id: string
  title: string
  html: string
  sectionIds: string[]
}

function headingId(title: string) {
  return title
    .toLowerCase()
    .replace(/[^\p{L}\p{N}\s-]/gu, '')
    .replace(/\s+/g, '-')
}

// Only the reviewed, bundled manual is rendered. No server or user content enters this renderer.
export function readManual(source: string, openingTitle = '快速找到要做的事'): ManualChapter[] {
  const body = source.split('<!-- manual:start -->')[1]?.split('<!-- manual:end -->')[0]
  if (!body || !source.includes('<!-- manual:end -->')) {
    throw new Error('使用手册缺少正文边界')
  }
  const md = new MarkdownIt({ html: false, linkify: false, typographer: false })
  const tokens = md.parse(body, {})
  const chapters: ManualChapter[] = []
  let start = 0
  let title = openingTitle
  const addChapter = (end: number) => {
    const content = tokens.slice(start, end)
    const sectionIds: string[] = []
    for (let i = 0; i < content.length; i++) {
      if (content[i].type !== 'heading_open' || content[i].tag !== 'h3') continue
      const id = headingId(content[i + 1].content)
      content[i].attrSet('id', id)
      content[i].attrSet('tabindex', '-1')
      sectionIds.push(id)
    }
    chapters.push({
      id: headingId(title),
      title,
      html: md.renderer.render(content, md.options, {}),
      sectionIds,
    })
  }
  for (let i = 0; i < tokens.length; i++) {
    if (tokens[i].type !== 'heading_open' || tokens[i].tag !== 'h2') continue
    const nextTitle = tokens[i + 1].content
    if (chapters.length === 0 && nextTitle === title) {
      // Keep the opening audience note with the quick index; the card supplies its heading.
      tokens.splice(i, 3)
      i--
      continue
    }
    addChapter(i)
    title = nextTitle
    start = i + 3
  }
  addChapter(tokens.length)
  return chapters
}
