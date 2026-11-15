import { expect, it } from 'vitest'
import { cardUsageLabel } from './card-design-usages'

it.each([
  [false, false, false, '未开放任何类型'],
  [true, false, false, 'QSL'],
  [false, true, false, '线上眼球'],
  [false, false, true, '线下眼球'],
  [true, true, false, 'QSL、线上眼球'],
  [true, false, true, 'QSL、线下眼球'],
  [false, true, true, '线上眼球、线下眼球'],
  [true, true, true, 'QSL、线上眼球、线下眼球'],
] as const)('分别呈现三个可用类型：%s / %s / %s', (qsl, eyeballOnline, eyeballOffline, label) => {
  expect(cardUsageLabel({ qsl, eyeballOnline, eyeballOffline })).toBe(label)
})
