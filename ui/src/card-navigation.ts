import type { LocationQuery, LocationQueryRaw } from 'vue-router'

export function cardListQuery(query: LocationQuery): LocationQueryRaw {
  return {
    page: query.page,
    ...(query.deleted === 'true'
      ? { deleted: 'true' }
      : query.pending === 'true'
        ? { pending: 'true' }
        : {}),
  }
}
