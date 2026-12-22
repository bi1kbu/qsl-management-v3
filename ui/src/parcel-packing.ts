import type { Card } from './card-api'
import type { ParcelContactInput, ParcelGroupInput, ParcelRoute, PostalContact } from './parcel-api'
import { postalAddressIssue } from './postal-address'

export type PackingCard = Card & { packingRecipientCallsign: string | null }

export interface PackingGroupDraft {
  key: string
  callsignId: string
  recipientCallsign: string
  email: string
  cards: PackingCard[]
}

export function packingFixedRecipient(group: PackingGroupDraft): string {
  return group.cards.find((card) => card.packingRecipientCallsign)?.packingRecipientCallsign || ''
}

// defineModel 的更新由父组件下一次渲染接回；新组和首张卡须作为一个值提交。
export function selectPackingCard(
  groups: PackingGroupDraft[],
  callsignId: string,
  targetKey: string,
  card: PackingCard,
  confirmedRecipient?: string,
): { groups: PackingGroupDraft[]; targetKey: string; error?: string; confirmRecipient?: string } {
  const target = groups.find((group) => group.key === targetKey && group.callsignId === callsignId)
  const fixedRecipient = card.packingRecipientCallsign ?? ''
  if (target) {
    const targetRecipient = target.recipientCallsign.trim().toUpperCase()
    if (!fixedRecipient && targetRecipient && confirmedRecipient !== targetRecipient) {
      return { groups, targetKey, confirmRecipient: targetRecipient }
    }
    if (fixedRecipient && targetRecipient && fixedRecipient !== targetRecipient) {
      return {
        groups,
        targetKey,
        error: `此卡的收件呼号为 ${fixedRecipient}，当前组为 ${target.recipientCallsign}。请换选对应收件组或新建另一组。`,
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
    addressLine1: contact.addressLine1 || null,
    addressLine2: contact.addressLine2,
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
    errors.push('请为每个确认组填写收件呼号。')
  if (contact) {
    if (!contact.recipient.trim() || !contact.addressLine2.trim())
      errors.push('请填写物理包裹收件人和街道、门牌号等详细地址。')
    const issue = postalAddressIssue(contact)
    if (issue) errors.push(issue)
    if (contact.route === 'BUREAU' && (!contact.bureauId || contact.bureauVersion === null))
      errors.push('请选用正式卡片局，并核对本次中转快照。')
  }
  return errors
}
export const parcelCommandUncertain = (wasUncertain: boolean, status: number | undefined) =>
  wasUncertain || status === undefined || status >= 500
