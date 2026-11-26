import type { LocationQuery, LocationQueryRaw } from 'vue-router'
import type { CardFilters } from './card-api'
import { orderDirection } from './table-order'

const stages = ['CREATION', 'MADE'] as const
const deliveries = [
  'UNPACKED',
  'AWAITING_DISPATCH',
  'DISPATCHED',
  'RECEIVED',
  'OPERATION_PENDING',
  'WAITING_RESEND',
  'VOIDED',
  'OFFLINE_PENDING',
  'OFFLINE_UNKNOWN',
  'HANDED_OVER',
] as const
const single = (value: LocationQuery[string]) => (typeof value === 'string' ? value : '')

export function cardFiltersFromQuery(query: LocationQuery): CardFilters {
  const keyword = single(query.keyword)
  const type = single(query.type)
  const exchangeId = single(query.exchangeId)
  const cardDesignId = single(query.cardDesignId)
  const stage = single(query.stage)
  const released = single(query.released)
  const delivery = single(query.delivery)
  return {
    ...(keyword ? { keyword } : {}),
    ...(type === 'QSL' || type === 'EYEBALL_ONLINE' || type === 'EYEBALL_OFFLINE' ? { type } : {}),
    ...(exchangeId ? { exchangeId } : {}),
    ...(cardDesignId ? { cardDesignId } : {}),
    ...(stages.some((item) => item === stage) ? { stage: stage as CardFilters['stage'] } : {}),
    ...(released === 'true' || released === 'false' ? { released: released === 'true' } : {}),
    ...(deliveries.some((item) => item === delivery)
      ? { delivery: delivery as CardFilters['delivery'] }
      : {}),
  }
}

export function cardFiltersQuery(filters: CardFilters): LocationQueryRaw {
  return {
    ...(filters.keyword ? { keyword: filters.keyword } : {}),
    ...(filters.type ? { type: filters.type } : {}),
    ...(filters.exchangeId ? { exchangeId: filters.exchangeId } : {}),
    ...(filters.cardDesignId ? { cardDesignId: filters.cardDesignId } : {}),
    ...(filters.stage ? { stage: filters.stage } : {}),
    ...(filters.released !== undefined ? { released: String(filters.released) } : {}),
    ...(filters.delivery ? { delivery: filters.delivery } : {}),
  }
}

export function cardListQuery(query: LocationQuery): LocationQueryRaw {
  return {
    page: query.page,
    idOrder: orderDirection(query.idOrder),
    ...(query.deliveryForm === 'PAPER' || query.deliveryForm === 'ELECTRONIC'
      ? { deliveryForm: query.deliveryForm }
      : {}),
    ...cardFiltersQuery(cardFiltersFromQuery(query)),
    ...(query.deleted === 'true'
      ? { deleted: 'true' }
      : query.pending === 'true'
        ? { pending: 'true' }
        : {}),
  }
}
