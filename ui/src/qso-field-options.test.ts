import { expect, it } from 'vitest'
import {
  bandsForFrequency,
  compareDecimal,
  frequencyMatchesBand,
  type QsoBandOption,
} from './qso-field-options'

const bands: QsoBandOption[] = [
  { name: '20m', from: '14', to: '14.35' },
  { name: '6m', from: '50', to: '54' },
  { name: '5m', from: '54.000001', to: '69.9' },
  { name: 'overlap-a', from: '100', to: '101' },
  { name: 'overlap-b', from: '100.5', to: '102' },
]

it('精确比较十进制边界并忽略无关的尾随零', () => {
  expect(compareDecimal('14.3500', '14.35')).toBe(0)
  expect(compareDecimal('54.0000009', '54.000001')).toBe(-1)
  expect(compareDecimal('1e2', '100')).toBeUndefined()
  expect(bandsForFrequency('14.3500001', bands)).toEqual([])
  expect(bandsForFrequency('54.0000009', bands)).toEqual([])
})

it('含首尾边界并保留多波段候选供用户选择', () => {
  expect(bandsForFrequency('14.000', bands)).toEqual(['20m'])
  expect(bandsForFrequency('14.35', bands)).toEqual(['20m'])
  expect(bandsForFrequency('54', bands)).toEqual(['6m'])
  expect(bandsForFrequency('54.000001', bands)).toEqual(['5m'])
  expect(bandsForFrequency('100.5', bands)).toEqual(['overlap-a', 'overlap-b'])
  expect(frequencyMatchesBand('100.5', 'overlap-b', bands)).toBe(true)
})
