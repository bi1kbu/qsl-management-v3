export const powerLevels = ['H', 'M', 'L'] as const

export function powerLevel(value: string) {
  const text = value.trim().toUpperCase()
  return powerLevels.find((level) => level === text)
}

export function formatPower(value: string | null | undefined) {
  if (!value?.trim()) return '未知'
  const level = powerLevel(value)
  return level ? `${level} 档` : `${value} W`
}

export function formatFieldValue(key: string, value: string | null) {
  if (!value) return '空'
  return key === 'txPwr' || key === 'rxPwr' ? formatPower(value) : value
}
