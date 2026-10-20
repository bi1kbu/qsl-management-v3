// JSON numbers cannot carry integers beyond this range without rounding in the browser.
export function stockQuantity(value: string): number | null {
  const text = value.trim()
  if (!/^\d+$/.test(text)) return null
  const quantity = Number(text)
  return Number.isSafeInteger(quantity) ? quantity : null
}
