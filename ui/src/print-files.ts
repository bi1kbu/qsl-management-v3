export type PrintFileKind = 'templates' | 'printer-profiles'
export type PrintContent = Record<string, unknown>
export interface PrintUpload {
  content: PrintContent
  printerModel?: string
}

// 只保留套打端测量和复测所需的数据，包含嵌套对象。队列、端口、原标定名称和进纸备注均留在本机。
const profileKeys = [
  'format',
  'version',
  'backend',
  'media',
  'widthMm',
  'heightMm',
  'orientation',
  'paperSource',
  'feedMode',
  'driverSnapshot',
  'dpiX',
  'dpiY',
  'reportedOriginMm',
  'printableCommandRectMm',
  'effectivePaperSource',
  'source',
  'calibration',
  'model',
  'safetyInsetMm',
  'correctionMm',
  'measuredPaperRectMm',
  'scaleY',
  'x',
  'y',
  'width',
  'height',
  'measurements',
  'commandMm',
  'actualMm',
  'validatedAt',
  'verification',
  'toleranceMm',
  'sheets',
  'targetMm',
  'residualMm',
]

function object(value: unknown): value is PrintContent {
  return !!value && typeof value === 'object' && !Array.isArray(value)
}

export function printPaperText(paper: unknown) {
  if (!object(paper)) return ''
  // 摘要和标定已给出进纸尺寸，只有模板的 page.width / height 是旋转前的画布。
  const rotated = paper.printRotation === 90 || paper.printRotation === -90
  const width = paper.widthMm ?? (rotated ? paper.height : paper.width)
  const height = paper.heightMm ?? (rotated ? paper.width : paper.height)
  if (typeof width !== 'number' || typeof height !== 'number') return ''
  return [
    `${width} × ${height} mm`,
    typeof paper.printRotation === 'number' && `旋转 ${paper.printRotation}°`,
    paper.orientation === 'portrait' && '纵向',
    paper.orientation === 'landscape' && '横向',
    paper.paperSource === 'driver-default'
      ? '默认纸源'
      : typeof paper.paperSource === 'string' && paper.paperSource,
    paper.feedMode === 'manual-single' && '手动逐张进纸',
  ]
    .filter(Boolean)
    .join(' · ')
}

async function readDocument(file: File): Promise<PrintContent> {
  if (file.size > 8 * 1024 * 1024) throw new Error('文件不能超过 8 MiB。')
  const bytes = await file.arrayBuffer()
  let text: string
  try {
    text = new TextDecoder('utf-8', { fatal: true }).decode(bytes)
  } catch {
    throw new Error('文件须为 UTF-8 编码，请重新导出。')
  }
  let value: unknown
  let members = 0
  try {
    value = JSON.parse(text, (_, parsed: unknown) => {
      if (typeof parsed === 'number' && !Number.isFinite(parsed))
        throw new Error('文件含不支持的数值，请重新导出。')
      if (object(parsed)) members += Object.keys(parsed).length
      return parsed
    })
  } catch (error) {
    if (error instanceof SyntaxError) throw new Error('JSON 格式无效，请重新导出。')
    throw error
  }
  if (!object(value)) throw new Error('请选择套打程序导出的 JSON 对象。')
  // 已通过语法校验的 JSON 中，每个字符串外的冒号都对应一个字段。解析后减少说明发生了同名覆盖。
  let quoted = false
  for (let i = 0; i < text.length; i++) {
    if (quoted && text[i] === '\\') i++
    else if (text[i] === '"') quoted = !quoted
    else if (!quoted && text[i] === ':') members--
  }
  if (members !== 0) throw new Error('JSON 对象中有重复字段，请核对文件。')
  return value
}

export async function readPrintFile(kind: PrintFileKind, file: File): Promise<PrintUpload> {
  const doc = await readDocument(file)
  if (kind === 'templates') {
    if (doc.format !== 'qsl-print-template') throw new Error('请选择套打模板文件。')
    if (typeof doc.name !== 'string' || !doc.name.trim() || doc.name.trim().length > 200)
      throw new Error('模板名称不能为空且不超过 200 个字符。')
    delete doc.printerProfile
    return { content: doc }
  }
  if (doc.format !== 'qsl-print-printer-profile') throw new Error('请选择打印机标定文件。')
  const { format, version, backend, media, driverSnapshot, calibration } = doc
  // 必须在筛选共享字段之前拦截估算结果，快速复测不能替代纸张范围实测。
  if (
    version === 3 ||
    'derived' in doc ||
    (object(calibration) && ('derived' in calibration || 'estimatedPaperRectMm' in calibration))
  )
    throw new Error('派生标定仅限本机使用。请先完整标定纸张范围并保存为 v1 或 v2，再共享。')
  if (version !== 1 && version !== 2) throw new Error('仅支持共享 v1 和 v2 标定。')
  if (
    !object(media) ||
    !object(driverSnapshot) ||
    !object(calibration) ||
    !calibration.validatedAt ||
    !object(calibration.measuredPaperRectMm)
  )
    throw new Error('请选择已完成复测并保存的标定文件。')
  const source = { format, version, backend, media, driverSnapshot, calibration }
  const content: PrintContent = JSON.parse(JSON.stringify(source, profileKeys))
  const model = doc.printerModel ?? (object(doc.printer) ? doc.printer.driverName : undefined)
  return { content, printerModel: typeof model === 'string' ? model.trim() : '' }
}

export function printDownload(kind: PrintFileKind, name: string, content: PrintContent) {
  const safeName = name.replace(/[<>:"/\\|?*\u0000-\u001f]/g, '_').slice(0, 100)
  return {
    filename:
      kind === 'templates' ? `模板-${safeName}.template.json` : `标定-${safeName}.printer.json`,
    blob: new Blob([JSON.stringify(content)], { type: 'application/json' }),
  }
}
