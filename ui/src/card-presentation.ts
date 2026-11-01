import type { InstancePermissions } from './api'
import type {
  Card,
  CardAction,
  CardActions,
  CardListItem,
  CardSummary,
  ProductionMethod,
} from './card-api'

export function cardTypeText(type: CardSummary['type']): string {
  return type === 'EYEBALL_OFFLINE'
    ? '线下眼球卡'
    : type === 'EYEBALL_ONLINE'
      ? '线上眼球卡'
      : 'QSL 卡'
}

export function cardDeliveryText(delivery: CardListItem['delivery']): string {
  return {
    UNPACKED: '未打包',
    AWAITING_DISPATCH: '待投递',
    DISPATCHED: '已投递未确认',
    RECEIVED: '已确认收到',
    OPERATION_PENDING: '包裹操作待补审计',
    WAITING_RESEND: '已取回待重寄',
    VOIDED: '已作废',
    OFFLINE_PENDING: '待面交',
    OFFLINE_UNKNOWN: '面交状态未知',
    HANDED_OVER: '已面交',
  }[delivery]
}

export function cardStageText(card: Pick<CardSummary, 'stage' | 'released' | 'voiding'>): string {
  if (card.voiding) return '已作废（保留耗用）'
  if (card.released) return '已释放'
  return { CREATION: '待制卡', MADE: '已制卡' }[card.stage]
}

export function productionMethodText(method: ProductionMethod): string {
  return method === 'HANDWRITTEN' ? '手写' : '外部打印'
}

// 动作来自服务端的当前权限与状态判断；缺失或版本不同的结果不能放行操作。
export function cardActionAllowed(
  actions: CardActions | undefined,
  action: CardAction,
  version: number | undefined,
): boolean {
  return !!actions && actions.version === version && actions.allowed.includes(action)
}

export function cardActionVisible(
  permissions: Pick<InstancePermissions, 'canContinueCards' | 'canManageExistingCards'>,
  actions: CardActions | undefined,
  action: CardAction,
  version: number | undefined,
): boolean {
  return (
    (action === 'SOFT_DELETE' || action === 'VOID'
      ? permissions.canManageExistingCards
      : permissions.canContinueCards) && cardActionAllowed(actions, action, version)
  )
}

// 完整读取和写入响应是本次内容的依据，不能只同步审计标记而留下旧状态、旧版本。
export function cardSummary(card: Card): CardSummary {
  return {
    ...(card.type ? { type: card.type } : {}),
    ...(card.handover !== undefined ? { handover: card.handover } : {}),
    cardId: card.cardId,
    version: card.version,
    callsignId: card.callsignId,
    cardDesignId: card.cardDesignId,
    batchId: card.batchId,
    designName: card.designName,
    stage: card.stage,
    released: card.released,
    voiding: card.voiding,
    deleted: card.deleted,
    qsoCount: card.qsoSnapshots.length,
    createdBy: card.createdBy,
    createdAt: card.createdAt,
    updatedBy: card.updatedBy,
    updatedAt: card.updatedAt,
    auditPending: card.auditPending,
    production: card.production,
  }
}
