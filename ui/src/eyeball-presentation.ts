import type { EyeballKind, GivingFact } from './eyeball-api'
export const eyeballKindText = (kind: EyeballKind) => (kind === 'OFFLINE' ? '线下眼球' : '线上眼球')
export function givingFactText(fact: GivingFact): string {
  return { GIVEN: '已给', NOT_GIVEN: '未给', UNKNOWN: '未知' }[fact]
}
// 历史给卡声明可以没有对应卡片；只提示与具体已面交事实直接矛盾的声明。
export function ownGivingConflict(ownGiving: GivingFact, handedOver: number): boolean {
  return ownGiving === 'NOT_GIVEN' && handedOver > 0
}
