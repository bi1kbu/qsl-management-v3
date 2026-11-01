import type { ParcelSummary } from './parcel-api'

export function parcelStageText(parcel: ParcelSummary): string {
  if (parcel.terminated) return '已退空'
  return parcel.dispatch ? '已投递' : '待投递'
}

export function parcelReceiptText(parcel: ParcelSummary): string {
  if (parcel.terminated) return '不适用'
  const groups = parcel.groups.filter((group) => group.cardIds.length > 0)
  if (groups.length > 0 && groups.every((group) => group.receipt)) return '已确认收到'
  return groups.some((group) => group.receipt) ? '部分确认收到' : '未确认收到'
}

export function parcelCardReceiptText(parcel: ParcelSummary, cardId: string): string {
  if (parcel.terminated) return '不适用'
  const groups = parcel.groups.filter((group) => group.cardIds.includes(cardId))
  const group = groups[0]
  if (!group || groups.length !== 1) return '收件结果待核对'
  return group.receipt ? '已确认收到' : '未确认收到'
}

export function parcelCanOperate(parcel: ParcelSummary): boolean {
  return !parcel.terminated && !parcel.auditPending
}
