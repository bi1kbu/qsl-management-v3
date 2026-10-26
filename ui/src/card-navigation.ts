import type { LocationQuery, LocationQueryRaw } from 'vue-router'
import type { CardFilters } from './card-api'

const stages = ['CREATION', 'REWORK', 'MADE'] as const
const deliveries = [
  'UNPACKED',
  'AWAITING_DISPATCH',
  'DISPATCHED',
  'RECEIVED',
  'RETURN_PENDING',
] as const
const single = (value: LocationQuery[string]) => (typeof value === 'string' ? value : '')

export function cardFiltersFromQuery(query: LocationQuery): CardFilters {
  const cardDesignId = single(query.cardDesignId)
  const batchId = single(query.batchId)
  const stage = single(query.stage)
  const released = single(query.released)
  const delivery = single(query.delivery)
  return {
    ...(cardDesignId ? { cardDesignId } : {}),
    ...(batchId ? { batchId } : {}),
    ...(stages.some((item) => item === stage) ? { stage: stage as CardFilters['stage'] } : {}),
    ...(released === 'true' || released === 'false' ? { released: released === 'true' } : {}),
    ...(deliveries.some((item) => item === delivery)
      ? { delivery: delivery as CardFilters['delivery'] }
      : {}),
  }
}

export function cardFiltersQuery(filters: CardFilters): LocationQueryRaw {
  return {
    ...(filters.cardDesignId ? { cardDesignId: filters.cardDesignId } : {}),
    ...(filters.batchId ? { batchId: filters.batchId } : {}),
    ...(filters.stage ? { stage: filters.stage } : {}),
    ...(filters.released !== undefined ? { released: String(filters.released) } : {}),
    ...(filters.delivery ? { delivery: filters.delivery } : {}),
  }
}

export function cardListQuery(query: LocationQuery): LocationQueryRaw {
  return {
    page: query.page,
    ...cardFiltersQuery(cardFiltersFromQuery(query)),
    ...(query.deleted === 'true'
      ? { deleted: 'true' }
      : query.pending === 'true'
        ? { pending: 'true' }
        : {}),
  }
}
