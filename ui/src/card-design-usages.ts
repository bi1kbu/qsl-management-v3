import type { CardUsages } from './card-api'

export const cardUsageOptions = [
  { key: 'qsl', label: 'QSL' },
  { key: 'eyeballOnline', label: '线上眼球' },
  { key: 'eyeballOffline', label: '线下眼球' },
] as const

export function cardUsageLabel(usages: CardUsages): string {
  return (
    cardUsageOptions
      .filter((option) => usages[option.key])
      .map((option) => option.label)
      .join('、') || '未开放任何类型'
  )
}
