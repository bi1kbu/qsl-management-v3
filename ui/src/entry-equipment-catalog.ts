import { shallowRef, watch, type InjectionKey, type ShallowRef } from 'vue'
import { api, type ReferenceSuggestions } from './api'
import { referenceApi, type EquipmentEntryOptions, type EquipmentCategory } from './reference-api'

type Candidate = ReferenceSuggestions['items'][number]
type IndexedModel = {
  candidate: Candidate
  brands: string[]
  terms: string[]
}

function searchKey(value: string) {
  return value.replace(/\s+/g, '').toUpperCase()
}

export function indexEquipmentCatalog(catalog: EquipmentEntryOptions) {
  const brands = new Map(catalog.brands.map((brand) => [searchKey(brand.name), brand.chineseName]))
  const models = new Map<EquipmentCategory, Map<string, IndexedModel>>()
  for (const model of catalog.models) {
    const chineseBrand = brands.get(searchKey(model.brand ?? ''))
    const value = [model.brand, model.model].filter(Boolean).join(' ')
    const translation = [chineseBrand || model.brand, model.chineseName || model.model]
      .filter(Boolean)
      .join(' ')
    const label = chineseBrand || model.chineseName ? `${value}（${translation}）` : value
    const indexed = {
      candidate: { id: value, value, label, source: 'MODEL' as const },
      brands: [model.brand ?? '', chineseBrand ?? ''].map(searchKey),
      terms: [value, translation, ...model.aliases].map(searchKey),
    }
    if (!models.has(model.category)) models.set(model.category, new Map())
    models.get(model.category)?.set(searchKey(value), indexed)
  }
  return models
}

export function equipmentCandidates(
  catalog: ReturnType<typeof indexEquipmentCatalog>,
  category: EquipmentCategory,
  modelQuery: string,
  brandQuery: string,
  history: readonly Candidate[],
) {
  const query = searchKey(modelQuery)
  const brand = searchKey(brandQuery)
  const models = catalog.get(category)
  const matches = (model: IndexedModel) =>
    model.brands.some((name) => name.includes(brand)) &&
    model.terms.some((term) => term.includes(query))
  const results = new Map<string, Candidate>()
  for (const item of history) {
    const key = searchKey(item.value)
    const indexed = models?.get(key)
    if (
      indexed ? matches(indexed) : !brand && searchKey(item.label || item.value).includes(query)
    ) {
      results.set(key, item)
    }
  }
  for (const [key, model] of models ?? []) {
    if (results.size >= 20) break
    if (!results.has(key) && matches(model)) results.set(key, model.candidate)
  }
  return [...results.values()].slice(0, 20)
}

interface EntryEquipmentSuggestions {
  catalog: ShallowRef<ReturnType<typeof indexEquipmentCatalog> | null | undefined>
  usedModels: (category: EquipmentCategory, call: string, subject: string) => Promise<Candidate[]>
}

export const entryEquipmentSuggestions: InjectionKey<EntryEquipmentSuggestions> = Symbol(
  'entryEquipmentSuggestions',
)

export function useEntryEquipmentSuggestions(enabled: () => boolean): EntryEquipmentSuggestions {
  // Only the current page retains the authenticated catalog and the current contact's history.
  const catalog: EntryEquipmentSuggestions['catalog'] = shallowRef()
  watch(
    enabled,
    (allowed, _, onCleanup) => {
      catalog.value = undefined
      if (!allowed) return
      let current = true
      onCleanup(() => (current = false))
      void referenceApi
        .equipmentEntryOptions()
        .then(indexEquipmentCatalog)
        .then((index) => {
          if (current) catalog.value = index
        })
        .catch(() => {
          if (current) catalog.value = null
        }) // Fall back to live suggestions.
    },
    { immediate: true },
  )

  let contact = ''
  const history = new Map<EquipmentCategory, Promise<Candidate[]>>()
  function usedModels(category: EquipmentCategory, call: string, subject: string) {
    const key = JSON.stringify([searchKey(call), searchKey(subject)])
    if (key !== contact) {
      history.clear()
      contact = key
    }
    const existing = history.get(category)
    if (existing) return existing
    const request = api
      .referenceSuggestions({ call, subject, field: category })
      .then(({ items }) => items.filter(({ source }) => source === 'USED'))
      .catch((error: unknown) => {
        if (history.get(category) === request) history.delete(category)
        throw error
      })
    history.set(category, request)
    return request
  }
  return { catalog, usedModels }
}
