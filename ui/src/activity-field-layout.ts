import type { ContestPresetField, PresetFieldWidth } from './activity-api'

export const presetFieldWidths: readonly PresetFieldWidth[] = ['1', '1/2', '1/3', '1/4']

export function isPresetFieldWidth(value: unknown): value is PresetFieldWidth {
  return presetFieldWidths.some((width) => width === value)
}

export function presetFieldRows<T extends Pick<ContestPresetField, 'row'>>(fields: readonly T[]) {
  const assigned = new Map<number, T[]>()
  const flexible: T[] = []
  for (const field of fields) {
    if (field.row == null) {
      flexible.push(field)
    } else {
      const group = assigned.get(field.row)
      if (group) group.push(field)
      else assigned.set(field.row, [field])
    }
  }
  const rows: { row: number | null; fields: T[] }[] = [...assigned]
    .sort(([left], [right]) => left - right)
    .map(([row, fields]) => ({ row, fields }))
  if (flexible.length) rows.push({ row: null, fields: flexible })
  return rows
}

export function movePresetField(
  fields: ContestPresetField[],
  sourceKey: string,
  targetKey: string,
) {
  const from = fields.findIndex((field) => field.adifKey === sourceKey)
  const to = fields.findIndex((field) => field.adifKey === targetKey)
  if (from < 0 || to < 0 || from === to) return
  const source = fields[from]
  const target = fields[to]
  if (!source || !target || (source.row ?? null) !== (target.row ?? null)) return
  fields.splice(from, 1)
  fields.splice(to, 0, source)
}
