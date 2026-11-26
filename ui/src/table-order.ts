import { computed, shallowRef } from 'vue'

export type OrderDirection = 'ASC' | 'DESC'

export function orderDirection(value: unknown): OrderDirection | undefined {
  return value === 'ASC' || value === 'DESC' ? value : undefined
}

type SortValue = string | number | null | undefined
const collator = new Intl.Collator('zh-CN', { numeric: true, sensitivity: 'base' })

export function sortRowsBy<Row>(
  rows: readonly Row[],
  value: (row: Row) => SortValue,
  direction?: OrderDirection,
): readonly Row[] {
  if (!direction) return rows
  return [...rows].sort((a, b) => {
    const left = value(a)
    const right = value(b)
    if (left == null) return right == null ? 0 : 1
    if (right == null) return -1
    const compared =
      typeof left === 'number' && typeof right === 'number'
        ? left - right
        : collator.compare(String(left), String(right))
    return direction === 'ASC' ? compared : -compared
  })
}

export function useTableSort<Row, Column extends string>(
  source: () => readonly Row[],
  columns: Record<Column, (row: Row) => SortValue>,
) {
  const order = shallowRef<{ column: Column; direction: OrderDirection }>()
  return {
    direction: (column: Column) =>
      order.value?.column === column ? order.value.direction : undefined,
    sort: (column: Column, direction: OrderDirection) => (order.value = { column, direction }),
    rows: computed(() => {
      const rows = source()
      if (!order.value) return rows
      const { column, direction } = order.value
      return sortRowsBy(rows, columns[column], direction)
    }),
  }
}

export function pageSelection(
  selected: readonly string[],
  ids: readonly string[],
  checked: boolean,
) {
  if (checked) return [...new Set([...selected, ...ids])]
  const page = new Set(ids)
  return selected.filter((id) => !page.has(id))
}
