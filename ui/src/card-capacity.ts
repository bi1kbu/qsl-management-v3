import { stockQuantity } from './stock-form'

export function parseQsoCapacity(value: string): number | null {
  const parsed = stockQuantity(value)
  return parsed !== null && parsed > 0 ? parsed : null
}
