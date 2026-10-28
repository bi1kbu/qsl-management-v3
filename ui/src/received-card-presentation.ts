import { cardTypeText } from './card-presentation'
import type { ReceivedCardDifference } from './received-card-api'
import { receivedTypeText } from './received-form'

export function displayReceivedCardDifference(
  difference: ReceivedCardDifference,
): ReceivedCardDifference {
  if (difference.field !== 'type') return difference
  const received = difference.receivedValue
  const card = difference.cardValue
  return {
    ...difference,
    receivedValue:
      received === 'QSL' || received === 'EYEBALL' || received === 'OTHER'
        ? receivedTypeText(received)
        : received,
    cardValue:
      card === 'QSL' || card === 'EYEBALL_ONLINE' || card === 'EYEBALL_OFFLINE'
        ? cardTypeText(card)
        : card,
  }
}
