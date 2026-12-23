import type { CardType } from './card-api'
import { cardTypeText } from './card-presentation'
import type { PrintBinding, PrintBindingCatalog, PrintDesign } from './print-binding-api'
import type { PrintFileSummary } from './print-file-api'

const usage = {
  QSL: 'qsl',
  EYEBALL_ONLINE: 'eyeballOnline',
  EYEBALL_OFFLINE: 'eyeballOffline',
} as const

export const bindingStateText: Record<PrintBinding['state'], string> = {
  READY: '已关联',
  DESIGN_UNAVAILABLE: '卡款或用途不可用',
  TEMPLATE_UNAVAILABLE: '模板不可用，请更换',
  DESIGN_CHANGED: '卡款版式已变，请重新确认',
  TEMPLATE_CHANGED: '模板已变，请重新确认',
  AUDIT_PENDING: '审计待补记',
  DELETED: '已解除',
}

export interface BindingRow {
  cardDesignId: string
  cardType: CardType
  design?: PrintDesign
  binding?: PrintBinding
  template?: PrintFileSummary
}

export function bindingRows(catalog: PrintBindingCatalog, templates: PrintFileSummary[]) {
  const designs = new Map(catalog.designs.map((design) => [design.cardDesignId, design]))
  const files = new Map(templates.map((item) => [item.id, item]))
  // 先保留已有记录，包括已失效的目标和解除待补，再补齐各卡款尚未关联的用途。
  const rows: BindingRow[] = catalog.items.map((binding) => ({
    binding,
    cardDesignId: binding.cardDesignId,
    cardType: binding.cardType,
    design: designs.get(binding.cardDesignId),
    template: files.get(binding.templateId),
  }))
  const used = new Set(rows.map((row) => `${row.cardDesignId}:${row.cardType}`))
  for (const design of catalog.designs) {
    if (!design.enabled) continue
    for (const cardType of Object.keys(usage) as CardType[]) {
      const { cardDesignId } = design
      if (design.usages[usage[cardType]] && !used.has(`${cardDesignId}:${cardType}`))
        rows.push({ design, cardDesignId, cardType })
    }
  }
  return rows
}

export function canChooseTemplate({ design, cardType, binding }: BindingRow) {
  return (
    !!design?.enabled &&
    !design.auditPending &&
    design.usages[usage[cardType]] &&
    !binding?.deleted &&
    !binding?.auditPending &&
    binding?.state !== 'AUDIT_PENDING' &&
    binding?.state !== 'DESIGN_UNAVAILABLE'
  )
}

export function matchesTemplate(row: BindingRow, template: PrintFileSummary) {
  const hints = template.bindingHints
  return (
    !template.auditPending &&
    !template.deleted &&
    !!hints?.supportedTypes.includes(row.cardType) &&
    (row.cardType !== 'QSL' || hints.qsoCapacity === row.design?.qsoCapacity)
  )
}

export function templateUsage(template: PrintFileSummary) {
  const hints = template.bindingHints
  if (!hints?.supportedTypes.length) return '仅可手选'
  return hints.supportedTypes
    .map((type) => (type === 'QSL' ? `QSL 卡（${hints.qsoCapacity} 条）` : cardTypeText(type)))
    .join('、')
}

export function referenceCounts(items: PrintBinding[]) {
  const counts = new Map<string, number>()
  for (const item of items) {
    if (!item.deleted) counts.set(item.templateId, (counts.get(item.templateId) ?? 0) + 1)
  }
  return counts
}
