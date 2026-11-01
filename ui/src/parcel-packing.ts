import type { Card } from './card-api'
import type { ParcelContactInput, ParcelGroupInput, ParcelRoute, PostalContact } from './parcel-api'
import { parcelCardHints } from './parcel-form'

export interface PackingGroupDraft {
  key: string
  callsignId: string
  recipientCallsign: string
  email: string
  cards: Card[]
}

export function packingFixedRecipient(group: PackingGroupDraft): string {
  return group.cards.map((card) => parcelCardHints(card).recipientCallsign).find(Boolean) || ''
}

// defineModel 的更新由父组件下一次渲染接回；新组和首张卡须作为一个值提交。
export function selectPackingCard(
  groups: PackingGroupDraft[],
  callsignId: string,
  targetKey: string,
  card: Card,
): { groups: PackingGroupDraft[]; targetKey: string; error?: string } {
  const target = groups.find((group) => group.key === targetKey && group.callsignId === callsignId)
  const fixedRecipient = parcelCardHints(card).recipientCallsign
  if (target) {
    if (
      fixedRecipient &&
      target.recipientCallsign.trim() &&
      fixedRecipient !== target.recipientCallsign.trim().toUpperCase()
    ) {
      return {
        groups,
        targetKey,
        error: `此卡可确定的主呼号为 ${fixedRecipient}，与当前组 ${target.recipientCallsign} 不同。请换选对应主呼号组或新建另一组；当前选择保持。`,
      }
    }
    return {
      groups: groups.map((group) =>
        group.key === target.key
          ? {
              ...group,
              recipientCallsign: fixedRecipient || group.recipientCallsign,
              cards: [...group.cards, card],
            }
          : group,
      ),
      targetKey: target.key,
    }
  }
  const group: PackingGroupDraft = {
    key: crypto.randomUUID(),
    callsignId,
    recipientCallsign: fixedRecipient,
    email: '',
    cards: [card],
  }
  return { groups: [...groups, group], targetKey: group.key }
}
export function packingGroups(groups: PackingGroupDraft[]): ParcelGroupInput[] {
  return groups
    .filter((group) => group.cards.length)
    .map((group) => ({
      callsignId: group.callsignId,
      recipientCallsign: group.recipientCallsign,
      email: group.email || null,
      cards: group.cards.map((card) => ({ cardId: card.cardId, cardVersion: card.version })),
    }))
}
export function packingContact(
  route: ParcelRoute,
  contact: PostalContact,
  bureauId: string | null,
  bureauVersion: number | null,
): ParcelContactInput {
  return {
    route,
    bureauId: route === 'BUREAU' ? bureauId : null,
    bureauVersion: route === 'BUREAU' ? bureauVersion : null,
    recipient: contact.recipient,
    address: contact.address,
    postalCode: contact.postalCode || null,
    country: contact.country || null,
    phone: contact.phone || null,
  }
}
export function packingErrors(groups: PackingGroupDraft[], contact?: ParcelContactInput): string[] {
  const active = groups.filter((group) => group.cards.length)
  const errors: string[] = []
  if (!active.length) errors.push('请至少选择一张卡片。')
  if (active.some((group) => !group.recipientCallsign.trim()))
    errors.push('请为每个确认组填写最终接收主呼号。')
  if (contact) {
    if (!contact.recipient.trim() || !contact.address.trim())
      errors.push('请填写物理包裹收件人和完整通信地址。')
    if (contact.route === 'BUREAU' && (!contact.bureauId || contact.bureauVersion === null))
      errors.push('请选用正式卡片局，并核对本次中转快照。')
  }
  return errors
}
export const parcelCommandUncertain = (wasUncertain: boolean, status: number | undefined) =>
  wasUncertain || status === undefined || status >= 500
