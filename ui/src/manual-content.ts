import MarkdownIt from 'markdown-it'

export interface ManualChapter {
  id: string
  title: string
  html: string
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
  let id = headingId(title)
  for (let i = 0; i < tokens.length; i++) {
    if (tokens[i].type !== 'heading_open' || tokens[i].tag !== 'h2') continue
    const nextTitle = tokens[i + 1].content
    if (chapters.length === 0 && nextTitle === title) {
      // Keep the opening audience note with the quick index; the card supplies its heading.
      tokens.splice(i, 3)
      i--
      continue
    }
    chapters.push({ id, title, html: md.renderer.render(tokens.slice(start, i), md.options, {}) })
    title = nextTitle
    id = headingId(title)
    start = i + 3
  }
  chapters.push({ id, title, html: md.renderer.render(tokens.slice(start), md.options, {}) })
  return chapters
}
