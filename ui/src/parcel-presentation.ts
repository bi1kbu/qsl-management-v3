import type { ParcelSummary } from './parcel-api'

export function parcelReturnPending(parcel: Pick<ParcelSummary, 'returnTask'>): boolean {
  return !!parcel.returnTask && !parcel.returnTask.completed
}

export function parcelStageText(parcel: ParcelSummary): string {
  if (parcelReturnPending(parcel)) return '退回未完成'
  if (parcel.terminated) return '已退空'
  return parcel.dispatch ? '已投递' : '待投递'
}

export function parcelReceiptText(parcel: ParcelSummary): string {
  if (parcelReturnPending(parcel) || parcel.terminated) return '不适用'
  return parcel.groups.length > 0 && parcel.groups.every((group) => group.receipt)
    ? '已确认收到'
    : '未确认收到'
}

export function parcelCanOperate(parcel: ParcelSummary): boolean {
  return !parcel.terminated && !parcelReturnPending(parcel) && !parcel.auditPending
}
